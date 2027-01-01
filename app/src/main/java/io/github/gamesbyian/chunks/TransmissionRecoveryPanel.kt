package io.github.gamesbyian.chunks

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.actionEnvironment
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun TransmissionRecoveryPanel(client: TransmissionClient, hash: String, clientId: String, label: String,
                                       directory: String, current: Boolean, copyOwner: DetailCopyOwner,
                                       acquire: () -> Boolean, settle: () -> Unit, ownerCurrent: () -> Boolean,
                                       folderPicker: RemotePathFolderPicker?, activity: (StripItem?) -> Unit,
                                       beginWrite: () -> Boolean, settleReceipt: (RemoteMovedFileRecovery.RestoreResult) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner by rememberUpdatedState(ownerCurrent)
    val ticket = RemoteCredentialLock.capture()
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val policy = TransferPrivacyPolicyStore.revision
    fun admitted() = copyOwner.current() && owner() && RemoteCredentialLock.current(ticket) &&
        visibility == TransferPrivacyRuntime.visibilityRevision && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
        policy == TransferPrivacyPolicyStore.revision
    fun matches(login: RemoteCredentials) = client.actionEnvironment != null &&
        client.actionEnvironment == actionEnvironment(RemoteBackendKind.TRANSMISSION, login)

    val store = remember(context) { RemotePathRuleStore(context) }
    val access = remember(client, clientId) { FileAccessState() }
    FileAccessRules(access, clientId, store)
    var document by remember(client, hash, visibility, lifecycle, policy, ticket) { mutableStateOf<PendingLocalAdd?>(null) }
    var probe by remember(client, hash, visibility, lifecycle, policy, ticket) { mutableStateOf<PendingLocalAdd?>(null) }
    var setup by remember(client, hash, visibility, lifecycle, policy, ticket) { mutableStateOf(false) }
    var choosing by remember { mutableStateOf<Boolean?>(null) }
    var reading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val latestCurrent by rememberUpdatedState(current)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val proof = choosing
        choosing = null
        if (uri == null || proof == null || !latestCurrent || !admitted()) return@rememberLauncherForActivityResult
        scope.launch {
            reading = true
            try {
                val loaded = try {
                    SharedTorrentDocument.readPickedLocal(context.contentResolver, uri) { admitted() }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    null
                }
                if (!admitted()) return@launch
                if (loaded == null || loaded.preview.infoHashV1 == null ||
                    !proof && !loaded.preview.infoHashV1.equals(hash, true)) {
                    problem = if (proof) tr("transmission_recovery_panel.choose_a_v1_torrent_for_a_completed",
                        "Choose a v1 .torrent for a completed transfer on this client.")
                        else tr("transmission_recovery_panel.choose_the_original_torrent_for_this_transfer",
                            "Choose the original .torrent for this transfer. The identity did not match.")
                } else if (proof) probe = loaded else document = loaded
            } finally { reading = false }
        }
    }
    fun choose(proof: Boolean) {
        if (!current || !admitted()) return
        problem = null
        choosing = proof
        try { picker.launch(arrayOf("*/*")) }
        catch (_: android.content.ActivityNotFoundException) {
            choosing = null
            problem = tr("common.no_document_picker_is_available", "No document picker is available.")
        }
    }
    val touch = Modifier.heightIn(min = 48.dp)
    val accessSetup: @Composable (searching: String?, connected: (String) -> Unit) -> Unit = { searching, connected ->
        val routePicker = folderPicker ?: rememberRemotePathFolderPicker()
        Text(tr("transmission_recovery_panel.a_new_route_needs_a_matching_torrent",
            "A new route needs a matching .torrent for a completed transfer on this Transmission account."))
        OutlinedButton({ choose(true) }, modifier = touch, enabled = current && !reading && choosing == null) {
            Text(if (probe == null) tr("transmission_recovery_panel.choose_a_completed_transfers_torrent",
                "Choose a completed transfer’s .torrent") else tr("transmission_recovery_panel.change_verification_torrent",
                "Change verification torrent"))
        }
        FileAccessEditor(clientId, label, current, access, store, ::mappedTree, System::currentTimeMillis,
            routePicker, tr("transmission_recovery_panel.checked_with_a_completed_transfers_torrent",
                "checked with a completed transfer’s .torrent"), { directory }, proofs = { root ->
                val selected = probe
                val id = selected?.preview?.infoHashV1
                val job = id?.let { client.torrent(it) }
                val path = job?.downloadDirectory
                if (selected != null && job != null && job.completedBytes == job.totalBytes &&
                    path != null && RemotePaths.contains(root, path) && admitted())
                    FileProofs.Some(FileProof(job, selected.bytes, null))
                else FileProofs.None(tr("transmission_recovery_panel.choose_the_matching_torrent_for_a_completed",
                    "Choose the matching .torrent for a completed transfer in this folder."))
            }, login = { savedLogin(context, clientId)?.takeIf(::matches) },
            lease = ::admitted, discoveryAllowed = ::matches, ready = connected, recoveryDirectory = searching,
            verified = { _, _, _ -> })
    }
    problem?.let { Text(it) }
    val definition = document
    if (definition == null) {
        Text(tr("transmission_recovery_panel.transmission_needs_the_original_torrent_to_verify",
            "Transmission needs the original .torrent to verify recovered files."))
        OutlinedButton({ choose(false) }, modifier = touch, enabled = current && !reading && choosing == null) {
            Text(tr("common.find_moved_or_renamed_files", "Find moved or renamed files…"))
        }
    } else {
        val preview = definition.preview
        val transfer = remember(definition, directory) {
            RemoteTransfer(hash, preview.name, preview.sizeBytes, 0, false, directory)
        }
        val binding = remember(client, definition, directory) {
            TransmissionRecoveryBinding(client, hash, directory) { definition.bytes }
        }
        val files = remember(clientId, label, copyOwner) { RemoteFilesOwner(clientId, label, copyOwner) }
        RecoveryReviewPanel(binding, transfer, files, current, acquire, settle, ownerCurrent, activity, ::matches, beginWrite, settleReceipt,
            setup = { connected -> accessSetup(directory, connected) })
    }

    TextButton({ setup = !setup }, modifier = touch, enabled = current) {
        Text(if (setup) tr("transmission_recovery_panel.close_file_access", "Close file access") else tr("transmission_recovery_panel.file_access", "File access…"))
    }
    if (setup) accessSetup(null) {}
}

@Composable
internal fun SelectedTransmissionRecovery(
    profile: CombinedReadOnlyProtocolProfile, rows: List<RemoteTransfer>, selection: Set<UnifiedTransferKey>,
    enabled: Boolean, activity: StripItem?, publish: (StripItem?) -> Unit, onChanged: () -> Unit,
    ownerCurrent: () -> Boolean
) {
    val generation = profile.identityWitness
    val client = remember(generation) { profile.operations?.invoke()?.client as? TransmissionClient } ?: return
    val current by rememberUpdatedState(ownerCurrent)
    val allowed by produceState(false, client, enabled) {
        value = if (!enabled || !current()) false else try {
            client.admitsRecovery() && current()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }
    SelectedRecoveryReview(client, rows, selection, enabled && allowed, activity) { row, eligible ->
        val hash = row.hash
        val owner = remember(client, hash) { DetailCopyOwner(client) { current() } }
        val receipts = ProtocolOperationReceipts.owner
        val key = remember(profile.id, hash) { ProtocolOperationReceiptOwner.Key(profile.id, hash) }
        val ticket = remember(key, generation) { AtomicReference<ProtocolOperationReceiptOwner.Ticket?>() }
        fun settle() { ticket.getAndSet(null)?.let(receipts::cancel) }
        DisposableEffect(ticket) { onDispose { settle() } }
        TransmissionRecoveryPanel(client, hash, profile.id, profile.label, row.directory,
            current = eligible && current() && receipts.receipt(key)?.blocksWrites != true,
            copyOwner = owner,
            acquire = {
                if (!current() || ticket.get() != null) false
                else receipts.begin(key, generation, ProtocolOperationKind.SET_LOCATION)?.let {
                    ticket.set(it)
                    true
                } ?: false
            }, settle = ::settle, ownerCurrent = { current() }, folderPicker = null, activity = publish,
            beginWrite = { ticket.get()?.let(receipts::possibleWrite) == true },
            settleReceipt = { result ->
                ticket.get()?.let { if (settleRecoveryReceipt(receipts, key, it, result) && current()) onChanged() }
            })
        if (receipts.receipt(key)?.canReconcile == true)
            Text(tr("transmission_recovery_panel.open_this_transfers_details_to_check_the",
                "Open this transfer’s Details to check the unresolved recovery receipt before sending another command."))
    }
}

internal fun settleRecoveryReceipt(
    owner: ProtocolOperationReceiptOwner, key: ProtocolOperationReceiptOwner.Key,
    ticket: ProtocolOperationReceiptOwner.Ticket, result: RemoteMovedFileRecovery.RestoreResult
): Boolean {
    val phase = owner.receipt(key)?.phase
    val outcome = when {
        result.complete || result.partial -> ClientOperationOutcome.Verified(key.hash, null)
        phase == ProtocolOperationReceiptOwner.Phase.PREFLIGHT -> ClientOperationOutcome.Refused(key.hash, result.message)
        else -> ClientOperationOutcome.Uncertain(key.hash, result.message)
    }
    owner.complete(ticket, outcome)
    return phase != ProtocolOperationReceiptOwner.Phase.PREFLIGHT
}
