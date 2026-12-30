package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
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
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rememberGuardedSettingApply
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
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
 * O122: the definitions of one snapshot that a client does not hold, registered there stopped.
 * [missing] is the job's stored identity to its name. No payload, start, historic folder or removal is involved.
 */
internal class ClientBackupPlan(
    val archive: SnapshotManifestV1.Verified, val missing: List<Pair<String, String>>, val present: Int,
    val defaultDirectory: String?, val priorities: Collection<ClientFilePriority>,
    /** v2 and hybrid definitions this client cannot take. */
    val unsupported: Int = 0,
    /** Links this client cannot take stopped. */
    val unsupportedMagnets: Int = 0
) {
    private val items = archive.manifest.items.associateBy { it.infoHashV1 }
    fun isMagnet(key: String) = items[key]?.recovery == SnapshotManifestV1.Recovery.MAGNET

    /** The saved link of this exact v1 topic, or null when it names anything else. */
    fun magnet(key: String): ClientAddSource.Magnet? = items[key]?.takeIf {
        it.recovery == SnapshotManifestV1.Recovery.MAGNET
    }?.let { item ->
        runCatching { ClientAddSource.Magnet(SnapshotAddDraft.Magnet.prepare(archive, item).link) }.getOrNull()?.takeIf { it.infoHash == key }
    }

    private val full = archive.manifest.bep52.filter { it.hasDefinition }.associateBy { it.identity.storedIdentity() }
    fun full(key: String): SnapshotManifestV1.Bep52Inventory? = full[key]

    companion object {
        const val MAX_ITEMS = 32

        /** The complete list is read now. A hybrid the client lists under its v1 hash counts as present. */
        suspend fun read(archive: SnapshotManifestV1.Verified, operations: ClientOperations,
                         port: FullBackupPort? = (operations.client as? QBittorrentClient)?.let(::QBittorrentBackupPort)): ClientBackupPlan {
            val session = operations.session(refresh = true)
            val rows = (operations.client as? Aria2Rpc.AddClient)?.listed() ?: operations.client.torrents()
            val held = HashSet<String>()
            val heldV2 = HashSet<String>()
            for (row in rows) {
                held += row.hash.lowercase()
                val identity = row.reportedBep52?.identity ?: continue
                identity.v1?.let { held += it.lowercase() }
                identity.v2?.let { heldV2 += it }
            }
            val full = archive.manifest.bep52.filter { it.hasDefinition }
            val offered = if (port?.accepts(session.version) == true) full else emptyList()
            // A client can also list the job by a prefix of its v2 digest or by a hybrid's v1 hash.
            val (fullThere, fullMissing) = offered.partition { row ->
                val v2 = requireNotNull(row.identity.v2)
                v2 in heldV2 || v2.take(40) in held ||
                    row.identity.v1?.let { it in held } == true
            }
            val takesMagnets = session.capabilities.containsAll(setOf(ClientCapability.ADD_MAGNET, ClientCapability.ADD_STOPPED))
            val magnets = archive.manifest.items.count { it.recovery == SnapshotManifestV1.Recovery.MAGNET && it.infoHashV1 !in held }
            val (there, missing) = archive.manifest.items.filter { it.recovery == SnapshotManifestV1.Recovery.METAINFO ||
                it.recovery == SnapshotManifestV1.Recovery.MAGNET && (takesMagnets || it.infoHashV1 in held) }
                .partition { it.infoHashV1 in held }
            return ClientBackupPlan(archive, missing.map { it.infoHashV1 to it.originalName } +
                fullMissing.map { it.identity.storedIdentity() to it.originalName }, there.size + fullThere.size,
                session.defaultDownloadDirectory, session.filePriorities, full.size - offered.size,
                if (takesMagnets) 0 else magnets)
        }
    }

    fun alias(hash: String): String? {
        full[hash]?.let { return it.displayAlias }
        return items[hash]?.settings?.displayAlias
    }

    /** Null when the snapshot has no file choices for this job. */
    fun choices(source: ClientAddSource.TorrentFile): SnapshotAddChoices.Choice? {
        val files = source.preview.files.withIndex().filterNot { it.value.padding }
            .map { DeclaredAddFile(it.index, it.value.path, it.value.sizeBytes) }
        if (files.size > AddFileChoices.MAX_LISTED) return null
        return SnapshotAddChoices.from(archive, source.infoHash, null, source.bytes)?.matchingLayout(files)
            ?.takeIf { it.skipped.isNotEmpty() || it.priorities.isNotEmpty() }
    }

    /** A client gets all of a job's choices or none of them. */
    fun stores(choice: SnapshotAddChoices.Choice) =
        (choice.skipped.isEmpty() || ClientFilePriority.SKIP in priorities) && priorities.containsAll(choice.priorities.values)
}

/** The v2 and hybrid registrations of a client that addresses a job by its complete identity. */
internal interface FullBackupPort {
    fun accepts(version: String?): Boolean
    suspend fun add(row: SnapshotManifestV1.Bep52Inventory, definition: ByteArray, folder: String, beforeWrite: () -> Unit): ClientOperationOutcome
    /** Sets the saved choices on the stopped job just registered. False when any of them was not confirmed. */
    suspend fun choose(job: ClientTorrent, saved: SnapshotAddChoices): Boolean
}

internal class QBittorrentBackupPort(private val client: QBittorrentClient) : FullBackupPort {
    override fun accepts(version: String?) = version in QBittorrentClient.fullIdentityVersions
    override suspend fun add(row: SnapshotManifestV1.Bep52Inventory, definition: ByteArray, folder: String, beforeWrite: () -> Unit) =
        client.registerStoppedDefinition(null, definition, row.identity, folder, prepare = { true }, beforeWrite = beforeWrite)

    override suspend fun choose(job: ClientTorrent, saved: SnapshotAddChoices): Boolean {
        val registration = job.reportedBep52 ?: return false
        var review = client.reviewReportedPriorities(registration) ?: return false
        val choice = saved.match(review.files.map { DeclaredAddFile(it.index, it.path, it.sizeBytes) },
            setOf(ClientFilePriority.NORMAL, ClientFilePriority.HIGH)) ?: return false
        val high = choice.priorities.filterValues { it == ClientFilePriority.HIGH }.keys
        // One write for each level, checked against the whole file list before and after.
        for ((files, level) in listOf(high to QBittorrentClient.WantedPriority.HIGH, choice.skipped to QBittorrentClient.WantedPriority.SKIP)) {
            if (files.isEmpty()) continue
            if (review.set(files.toSet(), level) !is ClientOperationOutcome.Verified) return false
            review = client.reviewReportedPriorities(registration) ?: return false
        }
        return true
    }
}

/**
 * Registers each chosen definition stopped, one at a time, through the same receipt and readback as a Copy to this
 * client. The first result that cannot be confirmed ends the run. Nothing is repeated.
 */
internal suspend fun restoreBackupTo(
    receipts: ProtocolOperationReceiptOwner, operations: ClientOperations, clientId: String,
    plan: ClientBackupPlan, chosen: List<String>, directory: String, saveName: suspend (hash: String, alias: String) -> Boolean,
    ownerCurrent: () -> Boolean, port: FullBackupPort? = (operations.client as? QBittorrentClient)?.let(::QBittorrentBackupPort),
    onResult: (ClientBatchResult) -> Unit
) {
    require(chosen.size in 1..ClientBackupPlan.MAX_ITEMS && chosen.distinct().size == chosen.size)
    ClientHashes.requireDirectory(directory)
    val names = plan.missing.toMap()
    for ((index, hash) in chosen.withIndex()) {
        val name = names.getValue(hash)
        val row = plan.full(hash)
        if (row != null) {
            val line = restoreFull(receipts, clientId, plan, row, name, directory, chosen.size - index, port, saveName, ownerCurrent)
            onResult(line)
            if (line.stopped) return
            continue
        }
        val source: ClientAddSource? = if (plan.isMagnet(hash)) plan.magnet(hash)
            else plan.archive.verifiedMetainfo(hash)?.let { runCatching { ClientAddSource.TorrentFile(it) }.getOrNull() }
        if (source == null || source.infoHash != hash) {
            onResult(ClientBatchResult(name, if (plan.isMagnet(hash)) "Not changed. Review its magnet in Add instead"
                else "Not changed. Its definition no longer matches", done = false))
            continue
        }
        val definition = source as? ClientAddSource.TorrentFile
        val saved = definition?.let(plan::choices)
        val choices = saved?.takeIf(plan::stores)
        val paths = definition?.preview?.files.orEmpty().map { it.path }
        val request = ClientAddRequest(source, directory.takeUnless { ClientHashes.sameDirectory(it, plan.defaultDirectory) }, startNow = false,
            skippedFiles = choices?.skipped.orEmpty().associateWith { paths[it] },
            filePriorities = choices?.priorities.orEmpty().mapValues { (file, level) -> ReviewedFilePriority(paths[file], level) })
        val ticket = if (!ownerCurrent()) null else receipts.begin(ProtocolOperationReceiptOwner.Key(clientId, hash),
            RemoteCredentialLock.capture().toString(), ProtocolOperationKind.COPY_TARGET)
        if (ticket == null) {
            onResult(notAttempted(name, chosen.size - index))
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
                is ClientOperationOutcome.Verified -> added(plan, hash, name, saved?.let { choices != null }, saveName, ownerCurrent)
                is ClientOperationOutcome.Refused -> ClientBatchResult(name, "Not changed. ${outcome.reason}", done = false)
                is ClientOperationOutcome.Pending, is ClientOperationOutcome.Uncertain -> ClientBatchResult(name,
                    "Not confirmed. The restore stopped here and nothing is repeated. Check this transfer in Details",
                    done = false, stopped = true)
            }
        } catch (_: CancellationException) {
            // The write fence cancels when the connection changes. This run itself may still be active.
            currentCoroutineContext().ensureActive()
            receipts.cancel(ticket)
            interrupted(name)
        } finally { receipts.cancel(ticket) }
        onResult(line)
        if (line.stopped) return
    }
}

private fun notAttempted(name: String, left: Int) = ClientBatchResult(name, "Not attempted" + (if (left > 1) ", with ${left - 1} more" else "") +
    ". The connection changed or an earlier request needs checking", done = false, stopped = true)

private fun interrupted(name: String) = ClientBatchResult(name,
    "Not confirmed. The connection changed. Nothing is repeated. Check this transfer in Details", done = false, stopped = true)

/** [chosen] is null when the snapshot has no file choices for the job and false when this client does not hold them. */
private suspend fun added(plan: ClientBackupPlan, key: String, name: String, chosen: Boolean?,
                          saveName: suspend (String, String) -> Boolean, ownerCurrent: () -> Boolean): ClientBatchResult {
    val alias = plan.alias(key)
    val named = alias == null || ownerCurrent() && saveName(key, alias)
    return ClientBatchResult(name, "Added stopped" + (if (plan.isMagnet(key)) " as a magnet. It has no file list until you start it" else "") +
        (if (chosen == true) " with its file choices" else "") +
        (if (chosen == false) ". Its file choices were not restored. Check them before starting it" else "") +
        (if (named) "" else ". Its display name was not restored"), done = true, attention = !named || chosen == false)
}

private suspend fun restoreFull(
    receipts: ProtocolOperationReceiptOwner, clientId: String, plan: ClientBackupPlan, row: SnapshotManifestV1.Bep52Inventory,
    name: String, directory: String, left: Int, port: FullBackupPort?, saveName: suspend (String, String) -> Boolean,
    ownerCurrent: () -> Boolean
): ClientBatchResult {
    val stored = row.identity.storedIdentity()
    val definition = withContext(Dispatchers.Default) { runCatching { plan.archive.originalDefinition(row) }.getOrNull() }
    if (definition == null || port == null) return ClientBatchResult(name, "Not changed. Its definition cannot be used here", done = false)
    val ticket = (if (!ownerCurrent()) null else receipts.begin(ProtocolOperationReceiptOwner.Key(clientId, stored),
        RemoteCredentialLock.capture().toString(), ProtocolOperationKind.FULL_COPY_TARGET)) ?: return notAttempted(name, left)
    return try {
        var sent = false
        val beforeWrite = {
            if (!ownerCurrent() || !sent && !receipts.possibleWrite(ticket).also { sent = it })
                throw ClientRefusedException("The selected connection changed")
        }
        withContext(RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary { beforeWrite() }) {
            val outcome = when (val result = port.add(row, definition, directory, beforeWrite)) {
                is ClientOperationOutcome.Verified -> result.copy(hash = stored)
                is ClientOperationOutcome.Pending -> result.copy(hash = stored)
                is ClientOperationOutcome.Refused -> result.copy(hash = stored)
                is ClientOperationOutcome.Uncertain -> result.copy(hash = stored)
            }
            val job = (outcome as? ClientOperationOutcome.Verified)?.observed
            val saved = if (job == null) null else withContext(Dispatchers.Default) {
                runCatching { SnapshotAddChoices.from(plan.archive, stored, row, definition) }.getOrNull()
            }
            val chosen = saved?.let { port.choose(requireNotNull(job), it) }
            receipts.complete(ticket, outcome)
            when (outcome) {
                is ClientOperationOutcome.Verified -> added(plan, stored, name, chosen, saveName, ownerCurrent)
                is ClientOperationOutcome.Refused -> ClientBatchResult(name, "Not changed. ${outcome.reason}", done = false)
                is ClientOperationOutcome.Pending, is ClientOperationOutcome.Uncertain -> ClientBatchResult(name,
                    "Not confirmed. The restore stopped here and nothing is repeated. Check this transfer in Details",
                    done = false, stopped = true)
            }
        }
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        receipts.cancel(ticket)
        interrupted(name)
    } finally { receipts.cancel(ticket) }
}

/** Client settings: choose a snapshot, then which of its missing transfers this client should hold, stopped. */
@Composable
internal fun ClientBackupRestore(profile: CombinedReadOnlyProtocolProfile, client: TorrentClient, ownerCurrent: () -> Boolean) =
    ClientBackupRestore(profile, remember(client) { ClientOperations(client) }, ownerCurrent)

@Composable
internal fun ClientBackupRestore(profile: CombinedReadOnlyProtocolProfile, operations: ClientOperations, ownerCurrent: () -> Boolean) =
    ClientBackupRestore(profile.id, profile.label, profile.aliasScope, operations, ownerCurrent = ownerCurrent)

/** [snapshot] is one chosen before connecting, for a client whose connection closes when a document picker opens. */
@Composable
internal fun ClientBackupRestore(clientId: String, label: String, aliasScope: String, operations: ClientOperations,
                                 snapshot: SnapshotManifestV1.Verified? = null, ownerCurrent: () -> Boolean) {
    val guard = rememberGuardedSettingApply(operations, ownerCurrent)
    key(operations, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision, RemoteCredentialLock.capture()) {
        val app = LocalContext.current.applicationContext
        val owner = remember(guard) { guard.capture() }
        ClientBackupRestorePanel(label, owner::current, given = snapshot?.let { { ClientBackupPlan.read(it, operations) } }, read = { uri ->
            ClientBackupPlan.read(withContext(Dispatchers.IO) { SnapshotDocumentReaderV1.inspect(app.contentResolver, uri) }, operations)
        }) { plan, chosen, directory, onResult ->
            ProtocolOperationReceipts.install(app)
            restoreBackupTo(ProtocolOperationReceipts.owner, operations, clientId, plan, chosen, directory, { key, alias ->
                withContext(Dispatchers.IO) {
                    val names = TransferAliasStore(app)
                    plan.full(key)?.let { names.saveVerifiedRestoredAlias(EnvironmentId(clientId), it.identity, alias) }
                        ?: names.saveVerifiedNewAddAlias(aliasScope, key, alias)
                }
            }, owner::current, onResult = onResult)
        }
    }
}

@Composable
internal fun ClientBackupRestorePanel(
    label: String, current: () -> Boolean, read: suspend (android.net.Uri) -> ClientBackupPlan,
    given: (suspend () -> ClientBackupPlan)? = null,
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
    fun compare(load: suspend () -> ClientBackupPlan) {
        if (busy || !current()) return
        busy = true
        notice = "Checking the snapshot and $label…"
        scope.launch {
            try {
                val found = load()
                if (!current()) return@launch
                plan = found
                folder = found.defaultDirectory.orEmpty()
                val left = if (found.unsupported == 0) "" else " ${found.unsupported} v2 or hybrid transfers cannot be restored here."
                val links = if (found.unsupportedMagnets == 0) "" else " ${found.unsupportedMagnets} magnets cannot be added stopped here."
                notice = when {
                    found.missing.isEmpty() && found.present == 0 -> "This snapshot has no .torrent definitions or magnets to restore here."
                    found.missing.isEmpty() -> "$label already has all ${found.present} transfers with definitions or magnets in this snapshot."
                    else -> "${found.missing.size} missing on $label · ${found.present} already there"
                } + left + links
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = "Could not verify this snapshot or read $label. Nothing was changed."
            } finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!awaiting) return@rememberLauncherForActivityResult
        awaiting = false
        if (uri != null) compare { read(uri) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Restore transfers to $label from a Chunks snapshot. Only transfers with an original .torrent definition or a magnet that " +
            "$label does not have are offered. They are added stopped, without any files.")
        OutlinedButton(enabled = !busy && !awaiting, modifier = touch, onClick = {
            if (!busy && !awaiting && current()) {
                plan = null; chosen = emptyMap(); results = emptyList(); notice = ""
                if (given != null) return@OutlinedButton compare(given)
                awaiting = true
                try { picker.launch(arrayOf("*/*")) } catch (_: Exception) {
                    awaiting = false
                    notice = "Could not open the document picker."
                }
            }
        }) { Text(if (given != null) "Compare the snapshot with $label" else "Choose a snapshot to restore from") }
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
    if (reviewing && ready != null) ReviewableAlertDialog(onDismissRequest = { reviewing = false },
        title = { Text("Restore ${chosen.size} to $label?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Added stopped in $folder. $label may check files that are already there. No files are copied and nothing is started. " +
                    "It stops at the first result it cannot confirm.")
                val links = chosen.keys.count(ready::isMagnet)
                if (links > 0) Text("$links of these ${if (links == 1) "is a magnet" else "are magnets"}. $label gets the file list from other " +
                    "peers only after you start it, so check the files then.")
                Text("Definitions and magnets can hold private tracker addresses, which $label receives. File choices and display names saved in the " +
                    "snapshot are restored where $label can store them. An existing display name is kept.")
                chosen.forEach { (hash, name) -> Text((if (ready.isMagnet(hash)) "Magnet · " else "") + "$name · $hash") }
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
