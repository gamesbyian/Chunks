package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.receiptHash
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun QBittorrentRunControl(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity, active: Boolean?,
    refresh: () -> Unit, ownerCurrent: () -> Boolean
) {
    val create = profile.operations ?: return
    val owner = ProtocolOperationReceipts.owner
    val key = ProtocolOperationReceiptOwner.Key(profile.id, registration.receiptHash)
    val receipt = owner.receipt(key)
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(ownerCurrent)
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val touch = Modifier.heightIn(min = 48.dp)
    val status = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (receipt != null) Text(receipt.description(), status)
    if (message.isNotEmpty()) Text(message, status)
    if (receipt?.canReconcile == true) {
        OutlinedButton(enabled = !busy, modifier = touch, onClick = {
            if (!latest() || busy) return@OutlinedButton
            busy = true
            scope.launch {
                try {
                    val result = checkRetainedProtocolReceipt(owner, receipt, create()) { latest() }
                    message = when (result) {
                        ProtocolReceiptCheck.RELEASED -> ""
                        ProtocolReceiptCheck.SAVE_FAILED -> RECEIPT_SAVE_FAILURE
                        else -> "Could not confirm this registration. No request was retried."
                    }
                    if (latest()) refresh()
                } finally { busy = false }
            }
        }) { Text("Check ${receipt.ticket.kind.label} without retrying") }
    } else if (active != null) {
        val kind = if (active) ProtocolOperationKind.QBITTORRENT_STOP else ProtocolOperationKind.QBITTORRENT_START
        Text("${kind.label} on ${profile.label} requires qBittorrent 5.1.0 or 5.3.1 with queueing off.")
        if (active) Text("Chunks reads the private definition to verify this job. Files are kept.")
        else Text("Chunks reads two private definitions and checks that every file is wanted. Start can allocate files, download and share data on this client.")
        OutlinedButton(enabled = !busy && !owner.blocksWrite(key), modifier = touch, onClick = {
            if (!latest() || busy) return@OutlinedButton
            val client = create().client as? QBittorrentClient ?: return@OutlinedButton
            if (!client.ownsProfile(profile.id)) return@OutlinedButton
            val credentials = RemoteCredentialLock.capture()
            val policy = TransferPrivacyPolicyStore.revision
            val lifecycle = TransferPrivacyRuntime.lifecycleRevision
            fun current() = latest() && RemoteCredentialLock.current(credentials) &&
                policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
            val ticket = owner.begin(key, profile.identityWitness, kind)
                ?: return@OutlinedButton
            busy = true
            message = ""
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val result = withContext(RemoteWriteOwnerFence(::current) + ClientOperationWriteBoundary {
                        if (!current() || !owner.possibleWrite(ticket)) throw ClientRefusedException("Review expired")
                    }) { client.setReportedStarted(registration, start = !active) }
                    owner.complete(ticket, result)
                    if (current()) {
                        message = ProtocolOperationText.describe(kind.label, result, profile.label)
                        refresh()
                    }
                } finally {
                    owner.cancel(ticket)
                    busy = false
                }
            }
        }) { Text("Verify and ${kind.label.lowercase()}") }
    }
}
