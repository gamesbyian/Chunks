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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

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
    Text(tr("aria_metadata_control.optional_ask_to_contact_trackers_and_peers",
        "Optional · Ask {label} to contact trackers and peers for metadata. This exposes the hash and the client's address. The " +
        "request can continue after you leave. Review the paused files in Details before starting them.",
        label))
    Text(tr("aria_metadata_control.v1_info_hash", "v1 info hash {hash}", hash))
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
                val result = withContext(owner.writeContext(ticket, ::current, tr("common.review_expired", "Review expired"))) { client.resolveMetadata(hash) }
                owner.complete(ticket, result)
                if (current()) message = when (result) {
                    is ClientOperationOutcome.Verified -> tr("aria_metadata_control.metadata_received_the_payload_is_paused_review",
                        "Metadata received. The payload is paused. Review files in Details.")
                    is ClientOperationOutcome.Refused -> tr("aria_metadata_control.nothing_sent_check_the_paused_magnet_and",
                        "Nothing sent. Check the paused magnet and other jobs in aria2.")
                    else -> tr("aria_metadata_control.check_the_transfer_in_details_do_not",
                        "Check the transfer in Details. Do not repeat the request.")
                }
            } finally { owner.cancel(ticket) }
        }
    }) { Text(tr("aria_metadata_control.fetch_metadata_only", "Fetch metadata only")) }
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
                    else -> tr("aria_metadata_control.could_not_check_this_registration_no_request",
                        "Could not check this registration. No request was repeated.")
                }
            } finally { busy = false }
        }
    }) { Text(tr("aria_metadata_control.check_registration_without_retrying", "Check registration without retrying")) }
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
            Text(if (running) tr("aria_metadata_control.review_the_active_magnet_payload_before_pausing",
                "Review the active magnet payload before pausing it.")
                else tr("aria_metadata_control.review_a_paused_magnet_payload_open_files",
                    "Review a paused magnet payload. Open Files to start or resume it. Selection changes require zero downloaded " +
                    "bytes."))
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
            }) { Text(if (busy) tr("aria_metadata_control.checking_magnet", "Checking magnet…") else tr("aria_metadata_control.review_magnet_payload", "Review magnet payload")) }
            if (failed) Text(tr("aria_metadata_control.no_eligible_magnet_pair_could_be_confirmed",
                "No eligible magnet pair could be confirmed. Check the jobs in aria2."))
        }
        return
    }
    OnDetailsDashboard {
        Text(if (running) tr("aria_metadata_control.active_payload", "Active payload · {reviewedName}", reviewed.name) else tr("aria_metadata_control.paused_payload",
            "Paused payload · {reviewedName}",
            reviewed.name))
        Text(tr("aria_metadata_control.folder", "Folder · {directory}", reviewed.directory))
        Text(tr("aria_metadata_control.aria2_gid", "aria2 GID · {payloadGid}", reviewed.payloadGid))
    }
    val seeding by androidx.compose.runtime.produceState<Aria2Rpc.HandoffSeeding?>(null, reviewed) {
        value = try { reviewed.seeding() } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
    }
    seeding?.let { InSection(DetailsSection.SPEED) {
        Text(tr("aria_metadata_control.seeding", "Seeding · {text}", it.text))
        Text(if (it.sameAsMagnet) tr("aria_metadata_control.these_are_the_limits_of_the_magnet",
            "These are the limits of the magnet, kept by the payload.")
            else tr("aria_metadata_control.the_payload_does_not_have_the_limits",
                "The payload does not have the limits of the magnet. Check them under Transfer limits before you start it."))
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
        }) { Text(if (busy) tr("aria_metadata_control.checking_metadata", "Checking metadata…") else if (running) tr("aria_metadata_control.review_active_metadata_lookup",
            "Review active metadata lookup") else tr("aria_metadata_control.review_paused_metadata_lookup",
            "Review paused metadata lookup")) }
        if (failed) Text(tr("aria_metadata_control.check_the_magnet_tracker_report_metadata_hold",
            "Check the magnet, tracker report, metadata hold and queue in aria2."))
        return
    }
    val action = if (reviewed.running) tr("aria_metadata_control.pause_metadata_lookup", "Pause metadata lookup") else tr("aria_metadata_control.resume_metadata_lookup",
        "Resume metadata lookup")
    Text(tr("aria_metadata_control.on", "{action} on {profileLabel} · {gid}", action, profile.label, reviewed.gid))
    Text(tr("aria_metadata_control.v1_info_hash_2", "v1 info hash {hash} · {folder}", hash, reviewed.folder))
    if (reviewed.running) Text(tr("aria_metadata_control.this_can_change_queue_order_other_waiting",
        "This can change queue order. Other waiting jobs must be paused. If the lookup finishes, the payload is a separate job."))
    else {
        Text(tr("aria_metadata_control.reported_tracker_hosts", "Reported tracker hosts · {hosts}", reviewed.hosts.joinToString()))
        Text(tr("aria_metadata_control.allow_this_existing_job_to_contact_trackers",
            "Allow this existing job to contact trackers and peers, exposing the hash and the client's address. The original link is " +
            "unavailable. The lookup may continue after leaving. Requires an idle client and a metadata hold. Review payload files " +
            "separately."))
    }
    OutlinedButton(enabled = current() && reviewed.available, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (grant !== reviewed || !current() || !reviewed.available) return@OutlinedButton
        val kind = if (reviewed.running) ProtocolOperationKind.ARIA_METADATA_STOP else ProtocolOperationKind.ARIA_METADATA
        val ticket = owner.begin(key, profile.identityWitness, kind)
            ?: return@OutlinedButton
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withContext(owner.writeContext(ticket, ::current, tr("common.review_expired", "Review expired"))) { reviewed.change() }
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
