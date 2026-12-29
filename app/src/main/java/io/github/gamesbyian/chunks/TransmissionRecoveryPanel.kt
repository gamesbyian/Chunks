package io.github.gamesbyian.chunks

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.actionEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                val loaded = withContext(Dispatchers.IO) {
                    try {
                        SharedTorrentDocument.readLocal(context.contentResolver, uri)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    }
                }
                if (!admitted()) return@launch
                if (loaded == null || loaded.preview.infoHashV1 == null ||
                    !proof && !loaded.preview.infoHashV1.equals(hash, true)) {
                    problem = if (proof) "Choose a v1 .torrent for a completed transfer on this client."
                        else "Choose the original .torrent for this transfer. The identity did not match."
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
            problem = "No document picker is available."
        }
    }
    val touch = Modifier.heightIn(min = 48.dp)
    problem?.let { Text(it) }
    val definition = document
    if (definition == null) {
        Text("Transmission needs the original .torrent to verify recovered files.")
        OutlinedButton({ choose(false) }, modifier = touch, enabled = current && !reading && choosing == null) {
            Text("Find moved or renamed files…")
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
        RecoveryReviewPanel(binding, transfer, files, current, acquire, settle, ownerCurrent, activity, ::matches, beginWrite, settleReceipt)
    }

    TextButton({ setup = !setup }, modifier = touch, enabled = current) {
        Text(if (setup) "Close file access" else "File access…")
    }
    if (setup) {
        val routePicker = folderPicker ?: rememberRemotePathFolderPicker()
        Text("A new route needs a matching .torrent for a completed transfer on this Transmission account.")
        OutlinedButton({ choose(true) }, modifier = touch, enabled = current && !reading && choosing == null) {
            Text(if (probe == null) "Choose a completed transfer’s .torrent" else "Change verification torrent")
        }
        FileAccessEditor(clientId, label, current, access, store, ::mappedTree, System::currentTimeMillis,
            routePicker, "checked with a completed transfer’s .torrent", { directory }, proofs = { root ->
                val selected = probe
                val id = selected?.preview?.infoHashV1
                val job = id?.let { client.torrent(it) }
                val path = job?.downloadDirectory
                if (selected != null && job != null && job.completedBytes == job.totalBytes &&
                    path != null && RemotePaths.below(root, path) != null && admitted())
                    FileProofs.Some(listOf(FileProof(job, selected.bytes, null)))
                else FileProofs.None("Choose the matching .torrent for a completed transfer in this folder.")
            }, login = { savedLogin(context, clientId)?.takeIf(::matches) },
            lease = ::admitted, discoveryAllowed = ::matches, verified = { _, _, _ -> })
    }
}
