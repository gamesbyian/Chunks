package io.github.gamesbyian.chunks.snapshots

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.AddFileChoices
import io.github.gamesbyian.chunks.ClientBatchResult
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.DeclaredAddFile
import io.github.gamesbyian.chunks.ProtocolOperationKind
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.ProtocolOperationReceipts
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rememberGuardedSettingApply
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.ReviewedFilePriority
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * O122: the v1 definitions of one snapshot that a client does not hold, registered there stopped.
 * [missing] is hash to name. No payload, start, historic folder or removal is involved.
 */
internal class ClientBackupPlan(
    val archive: SnapshotManifestV1.Verified, val missing: List<Pair<String, String>>, val present: Int,
    val defaultDirectory: String?, val priorities: Collection<ClientFilePriority>
) {
    companion object {
        const val MAX_ITEMS = 32

        /** The complete list is read now. A hybrid the client lists under its v1 hash counts as present. */
        suspend fun read(archive: SnapshotManifestV1.Verified, operations: ClientOperations): ClientBackupPlan {
            val session = operations.session(refresh = true)
            val held = operations.client.torrents().flatMap { listOfNotNull(it.hash, it.reportedBep52?.identity?.v1) }
                .mapTo(HashSet()) { it.lowercase() }
            val (there, missing) = archive.manifest.items.filter { it.recovery == SnapshotManifestV1.Recovery.METAINFO }
                .partition { it.infoHashV1 in held }
            return ClientBackupPlan(archive, missing.map { it.infoHashV1 to it.originalName }, there.size,
                session.defaultDownloadDirectory, session.filePriorities)
        }
    }

    fun alias(hash: String): String? = archive.manifest.items.singleOrNull { it.infoHashV1 == hash }?.settings?.displayAlias

    /** Null when the snapshot has no file choices for this job or the client cannot store all of them. */
    fun choices(source: ClientAddSource.TorrentFile): SnapshotAddChoices.Choice? {
        val files = source.preview.files.withIndex().filterNot { it.value.padding }
            .map { DeclaredAddFile(it.index, it.value.path, it.value.sizeBytes) }
        if (files.size > AddFileChoices.MAX_LISTED) return null
        return SnapshotAddChoices.from(archive, source.infoHash, null, source.bytes)?.matchingLayout(files)?.takeIf {
            (it.skipped.isEmpty() || ClientFilePriority.SKIP in priorities) && priorities.containsAll(it.priorities.values)
        }?.takeIf { it.skipped.isNotEmpty() || it.priorities.isNotEmpty() }
    }
}

/**
 * Registers each chosen definition stopped, one at a time, through the same receipt and readback as a Copy to this
 * client. The first result that cannot be confirmed ends the run. Nothing is repeated.
 */
internal suspend fun restoreBackupTo(
    receipts: ProtocolOperationReceiptOwner, operations: ClientOperations, clientId: String,
    plan: ClientBackupPlan, chosen: List<String>, directory: String, saveName: suspend (hash: String, alias: String) -> Boolean,
    ownerCurrent: () -> Boolean, onResult: (ClientBatchResult) -> Unit
) {
    require(chosen.size in 1..ClientBackupPlan.MAX_ITEMS && chosen.distinct().size == chosen.size)
    ClientHashes.requireDirectory(directory)
    val names = plan.missing.toMap()
    for ((index, hash) in chosen.withIndex()) {
        val name = names.getValue(hash)
        val source = plan.archive.verifiedMetainfo(hash)?.let { runCatching { ClientAddSource.TorrentFile(it) }.getOrNull() }
        if (source == null || source.infoHash != hash) {
            onResult(ClientBatchResult(name, "Not changed. Its definition no longer matches", done = false))
            continue
        }
        val choices = plan.choices(source)
        val paths = source.preview.files.map { it.path }
        val request = ClientAddRequest(source, directory.takeUnless { ClientHashes.sameDirectory(it, plan.defaultDirectory) }, startNow = false,
            skippedFiles = choices?.skipped.orEmpty().associateWith { paths[it] },
            filePriorities = choices?.priorities.orEmpty().mapValues { (file, level) -> ReviewedFilePriority(paths[file], level) })
        val ticket = if (!ownerCurrent()) null else receipts.begin(ProtocolOperationReceiptOwner.Key(clientId, hash),
            RemoteCredentialLock.capture().toString(), ProtocolOperationKind.COPY_TARGET)
        val left = chosen.size - index
        if (ticket == null) {
            onResult(ClientBatchResult(name, "Not attempted" + (if (left > 1) ", with ${left - 1} more" else "") +
                ". The connection changed or an earlier request needs checking", done = false, stopped = true))
            return
        }
        val line = try {
            var sent = false
            val outcome = withContext(RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary {
                if (!ownerCurrent() || !sent && !receipts.possibleWrite(ticket).also { sent = it })
                    throw ClientRefusedException("The selected connection changed")
            }) { operations.add(request, reviewedDefaultDirectory = directory) }
            receipts.complete(ticket, outcome)
            when (outcome) {
                is ClientOperationOutcome.Verified -> {
                    val alias = plan.alias(hash)
                    val named = alias == null || ownerCurrent() && saveName(hash, alias)
                    ClientBatchResult(name, "Added stopped" + (if (choices != null) " with its file choices" else "") +
                        (if (named) "" else ". Its display name was not restored"), done = true, attention = !named)
                }
                is ClientOperationOutcome.Refused -> ClientBatchResult(name, "Not changed. ${outcome.reason}", done = false)
                is ClientOperationOutcome.Pending, is ClientOperationOutcome.Uncertain -> ClientBatchResult(name,
                    "Not confirmed. The restore stopped here and nothing is repeated. Check this transfer in Details",
                    done = false, stopped = true)
            }
        } catch (_: CancellationException) {
            // The write fence cancels when the connection changes. This run itself may still be active.
            currentCoroutineContext().ensureActive()
            receipts.cancel(ticket)
            ClientBatchResult(name, "Not confirmed. The connection changed. Nothing is repeated. Check this transfer in Details",
                done = false, stopped = true)
        } finally { receipts.cancel(ticket) }
        onResult(line)
        if (line.stopped) return
    }
}

/** Client settings: choose a snapshot, then which of its missing transfers this client should hold, stopped. */
@Composable
internal fun ClientBackupRestore(profile: CombinedReadOnlyProtocolProfile, client: TorrentClient, ownerCurrent: () -> Boolean) {
    val guard = rememberGuardedSettingApply(client, ownerCurrent)
    key(client, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision, RemoteCredentialLock.capture()) {
        val app = LocalContext.current.applicationContext
        val owner = remember(guard) { guard.capture() }
        val operations = remember(client) { ClientOperations(client) }
        ClientBackupRestorePanel(profile.label, owner::current, read = { uri ->
            ClientBackupPlan.read(withContext(Dispatchers.IO) { SnapshotDocumentReaderV1.inspect(app.contentResolver, uri) }, operations)
        }) { plan, chosen, directory, onResult ->
            ProtocolOperationReceipts.install(app)
            restoreBackupTo(ProtocolOperationReceipts.owner, operations, profile.id, plan, chosen, directory, { hash, alias ->
                withContext(Dispatchers.IO) { TransferAliasStore(app).saveVerifiedNewAddAlias(profile.aliasScope, hash, alias) }
            }, owner::current, onResult)
        }
    }
}

@Composable
internal fun ClientBackupRestorePanel(
    label: String, current: () -> Boolean, read: suspend (android.net.Uri) -> ClientBackupPlan,
    restore: suspend (ClientBackupPlan, List<String>, String, (ClientBatchResult) -> Unit) -> Unit
) {
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf<ClientBackupPlan?>(null) }
    var chosen by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var folder by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var awaiting by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<ClientBatchResult>>(emptyList()) }
    val touch = Modifier.heightIn(min = 48.dp)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!awaiting) return@rememberLauncherForActivityResult
        awaiting = false
        if (uri == null || busy || !current()) return@rememberLauncherForActivityResult
        busy = true
        notice = "Checking the snapshot and $label…"
        scope.launch {
            try {
                val found = read(uri)
                if (!current()) return@launch
                plan = found
                folder = found.defaultDirectory.orEmpty()
                notice = when {
                    found.missing.isEmpty() && found.present == 0 -> "This snapshot has no original v1 .torrent definitions to restore."
                    found.missing.isEmpty() -> "$label already has all ${found.present} transfers with definitions in this snapshot."
                    else -> "${found.missing.size} missing on $label · ${found.present} already there"
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = "Could not verify this snapshot or read $label. Nothing was changed."
            } finally { busy = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Restore transfers to $label from a Chunks snapshot. Only transfers with an original .torrent definition that " +
            "$label does not have are offered. They are added stopped, without any files.")
        OutlinedButton(enabled = !busy && !awaiting, modifier = touch, onClick = {
            if (!busy && !awaiting && current()) {
                plan = null; chosen = emptyMap(); results = emptyList(); notice = ""
                awaiting = true
                try { picker.launch(arrayOf("*/*")) } catch (_: Exception) {
                    awaiting = false
                    notice = "Could not open the document picker."
                }
            }
        }) { Text("Choose a snapshot to restore from") }
        val ready = plan
        if (ready != null && ready.missing.isNotEmpty()) {
            SnapshotSelection(ready.missing, chosen, !busy, ClientBackupPlan.MAX_ITEMS, minimum = 1) { if (!busy) chosen = it }
            OutlinedTextField(folder, { if (!busy) folder = it.take(4096) }, enabled = !busy, singleLine = true,
                label = { Text("Folder on $label") }, modifier = Modifier.fillMaxWidth())
            OutlinedButton(enabled = !busy && chosen.isNotEmpty() && ClientHashes.usableDirectory(folder), modifier = touch,
                onClick = { if (current()) reviewing = true }) { Text("Review restore of ${chosen.size}…") }
        }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        results.forEach { Text("${it.name}: ${it.text}") }
    }
    val ready = plan
    if (reviewing && ready != null) AlertDialog(onDismissRequest = { reviewing = false },
        title = { Text("Restore ${chosen.size} to $label?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Added stopped in $folder. $label may check files that are already there. No files are copied and nothing is started. " +
                    "It stops at the first result it cannot confirm.")
                Text("Definitions can hold private tracker addresses, which $label receives. File choices and display names saved in the " +
                    "snapshot are restored where $label can store them. An existing display name is kept.")
                chosen.forEach { (hash, name) -> Text("$name · $hash") }
            }
        },
        confirmButton = {
            TextButton(modifier = touch, onClick = {
                reviewing = false
                if (!busy && current()) {
                    busy = true
                    val items = chosen.keys.toList()
                    val place = folder
                    results = emptyList()
                    notice = "Restoring to $label…"
                    scope.launch {
                        try {
                            restore(ready, items, place) { results = results + it }
                            notice = "${results.count { it.done }} of ${items.size} restored to $label."
                            // The list was read before these changes. Another restore starts from a new read.
                            plan = null
                            chosen = emptyMap()
                        } finally { busy = false }
                    }
                }
            }) { Text("Restore stopped") }
        },
        dismissButton = { TextButton(modifier = touch, onClick = { reviewing = false }) { Text("Cancel") } })
}
