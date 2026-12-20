package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.rpc.lifecycleState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.BitCometInventory
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.ReportedPieceLayout
import io.github.gamesbyian.chunks.rpc.TransportFailure
import io.github.gamesbyian.chunks.snapshots.SelectedClientInventory
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal enum class InspectableRemoteClient(val title: String, val versionHint: String) {
    BIGLYBT("BiglyBT", "BiglyBT 4.2.0.0 with XMWebUI 1.3.3"),
    ARIA2("aria2", "aria2 1.37.0 with BitTorrent enabled"),
    BITCOMET("BitComet", "WebUI root, tested with 2.23.1. Read-only XML. Use WebUI credentials, never a mobile token.")
}

internal class ClientInventoryReview(val version: String, val rows: List<Row>, val otherJobs: Int = 0,
    val positionContext: String? = null, val ariaQueue: Pair<Aria2Rpc, Aria2Rpc.QueueReview>? = null) {
    class Row(val name: String, val identityLabel: String, val reportedHash: String, val bytes: Long?,
        val position: String? = null, val readFiles: (suspend () -> List<FileFact>)? = null,
        val readPieces: (suspend () -> ReportedPieceLayout)? = null, val activity: String? = null)

    class FileFact(val path: String, val sizeBytes: Long, val completedBytes: Long, val wanted: Boolean,
                   val priority: io.github.gamesbyian.chunks.rpc.ClientFilePriority? = null)
}

private sealed interface InspectedJobReport {
    class Files(val row: ClientInventoryReview.Row, val files: List<ClientInventoryReview.FileFact>) : InspectedJobReport
    class Pieces(val row: ClientInventoryReview.Row, val pieces: ReportedPieceLayout,
                 val client: InspectableRemoteClient) : InspectedJobReport
}

private class ClientInspectionFailure(val message: String, error: Throwable? = null) {
    val transport = error?.let { TransportFailure.stageOf(it) }?.takeUnless { it == TransportFailure.Stage.UNKNOWN }?.explanation
}

internal suspend fun inspectAdditionalClient(kind: InspectableRemoteClient, credentials: RemoteCredentials): ClientInventoryReview =
    withTimeout(45_000L) {
        when (kind) {
            InspectableRemoteClient.BIGLYBT -> {
                val rpc = BiglyBtRpc(credentials)
                val result = rpc.inspect()
                ClientInventoryReview("BiglyBT ${result.engineVersion} · XMWebUI ${result.webUiVersion}",
                    result.jobs.map { job ->
                        val readFiles: (suspend () -> List<ClientInventoryReview.FileFact>)? =
                            if (job.metadataKnown && job.totalBytes != null && job.reportedDirectory != null) {
                                {
                                    rpc.inspectFiles(job).map {
                                        ClientInventoryReview.FileFact(it.path, it.sizeBytes, it.completedBytes, it.wanted, it.priority)
                                    }
                                }
                            } else null
                        ClientInventoryReview.Row(job.name, "Reported WebUI hash", job.reportedHash, job.totalBytes,
                            job.queuePosition?.let { position -> "Native queue position $position of ${result.jobs.size}" },
                            readFiles, readPieces = if (readFiles != null && (job.totalBytes ?: 0) > 0) {
                                { rpc.inspectPieces(job) }
                            } else null, activity = buildList {
                                if (!job.metadataKnown) add("Metadata pending")
                                if (job.selectedCompletedBytes != null && job.selectedBytes != null)
                                    add("${job.selectedCompletedBytes} of ${job.selectedBytes} selected bytes reported complete")
                                job.downloadBytesPerSecond?.let { add("Down $it B/s") }
                                job.uploadBytesPerSecond?.let { add("Up $it B/s") }
                            }.joinToString(" · ").ifEmpty { null })
                    }, positionContext = "Positions are from the full native list, including jobs awaiting metadata.")
            }
            InspectableRemoteClient.BITCOMET -> {
                val inventory = BitCometInventory.inspect(credentials)
                ClientInventoryReview("BitComet WebUI · XML inventory · Version not reported",
                    inventory.tasks.map { task ->
                        ClientInventoryReview.Row(task.name, "Reported v1 hash", task.hash, task.size,
                            if (task.running) "Reported running" else "Activity unconfirmed",
                            activity = buildList {
                                task.progressPermille?.let { add("Reported progress ${it / 10}.${it % 10}%") }
                                task.downloadedBytes?.let { add("$it bytes downloaded") }
                            }.joinToString(" · ").ifEmpty { null })
                    }, inventory.others, "Reported hashes are for inspection only. No saved account or commands.")
            }
            InspectableRemoteClient.ARIA2 -> {
                val rpc = Aria2Rpc(credentials.endpoint, credentials.password)
                val result = rpc.inspectWithMetadataReport()
                ClientInventoryReview("aria2 ${result.version}",
                    result.torrents.map { torrent ->
                        val readFiles: (suspend () -> List<ClientInventoryReview.FileFact>)? =
                            if (rpc.canInspectFiles(torrent)) {
                                {
                                    rpc.inspectFiles(torrent).map {
                                        ClientInventoryReview.FileFact(it.path, it.sizeBytes, it.completedBytes, it.wanted)
                                    }
                                }
                            } else null
                        ClientInventoryReview.Row(torrent.name, "Reported BitTorrent info hash", torrent.infoHash, torrent.totalBytes,
                            torrent.waitingPosition?.let { position -> "Native waiting position $position of ${result.waitingCount}" },
                            readFiles, readPieces = if (rpc.canInspectPieces(torrent)) {
                                { rpc.inspectPieces(torrent) }
                            } else null, activity = if (torrent.metadataPending) "Metadata pending" else
                                "${torrent.completedBytes} bytes reported complete · ${torrent.uploadedBytes} bytes uploaded\n" +
                                    "Down ${torrent.downloadBytesPerSecond} B/s · Up ${torrent.uploadBytesPerSecond} B/s")
                    },
                    result.nonTorrentCount, "Positions are from the full waiting list, including other download types.")
            }
        }
    }

/** A one-shot Connections tool. It does not participate in saved-profile connection state. */
@Composable
internal fun AdditionalClientInspection(
    load: suspend (InspectableRemoteClient, RemoteCredentials) -> ClientInventoryReview = ::inspectAdditionalClient
) {
    var open by remember { mutableStateOf(false) }
    var queueClient by remember { mutableStateOf<InspectableRemoteClient?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Inspect an additional client")
        }
        OutlinedButton(onClick = { queueClient = InspectableRemoteClient.ARIA2 },
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Review aria2 queue")
        }
        OutlinedButton(onClick = { queueClient = InspectableRemoteClient.BIGLYBT },
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Review BiglyBT queue")
        }
    }
    if (open) AdditionalClientInspectionDialog(load) { open = false }
    when (queueClient) {
        InspectableRemoteClient.ARIA2 -> AdditionalClientInspectionDialog(load = { _, credentials ->
            val rpc = Aria2Rpc(credentials.endpoint, credentials.password)
            ClientInventoryReview("aria2 1.37.0", emptyList(), ariaQueue = rpc to rpc.reviewQueue())
        }, queueMode = true) { queueClient = null }
        InspectableRemoteClient.BIGLYBT -> BiglyBtQueueReviewDialog { queueClient = null }
        InspectableRemoteClient.BITCOMET, null -> Unit
    }
}

@Composable
internal fun AdditionalClientInspectionDialog(
    load: suspend (InspectableRemoteClient, RemoteCredentials) -> ClientInventoryReview,
    queueMode: Boolean = false,
    initial: ClientInventoryReview? = null,
    connectedNotice: String? = null,
    openLimits: (() -> Unit)? = null,
    openOrder: (() -> Unit)? = null,
    openTransfers: (suspend (Boolean) -> Unit)? = null,
    close: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var client by remember { mutableStateOf(if (queueMode) InspectableRemoteClient.ARIA2 else InspectableRemoteClient.BIGLYBT) }
    var endpoint by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<ClientInventoryReview?>(initial) }
    var error by remember { mutableStateOf<ClientInspectionFailure?>(null) }
    var page by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var jobReport by remember { mutableStateOf<InspectedJobReport?>(null) }
    val busy = job != null

    fun clearReview() {
        result = null
        jobReport = null
        error = null
        page = 0
        query = ""
    }

    fun dismiss() {
        job?.cancel()
        secret = ""
        clearReview()
        close()
    }

    fun inspectJob(review: ClientInventoryReview, read: suspend () -> InspectedJobReport, failed: String) {
        if (job != null || result !== review) return
        jobReport = null
        error = null
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val found = withTimeout(40_000L) { read() }
                if (result === review) jobReport = found
            } catch (_: TimeoutCancellationException) {
                error = ClientInspectionFailure("The client did not answer before the selected job inspection timed out.")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = ClientInspectionFailure(failed, failure)
            } finally {
                job = null
            }
        }
        job = request
        request.start()
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) dismiss() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(if (queueMode) "Review aria2 queue" else "Read-only client inspection") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (initial != null) {
                    Text(requireNotNull(connectedNotice))
                    if (openOrder != null) OutlinedButton(onClick = openOrder,
                        enabled = !busy && jobReport == null, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Open BiglyBT queue order")
                    }
                    if (openLimits != null) OutlinedButton(onClick = openLimits,
                        enabled = !busy && jobReport == null, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Open BiglyBT queue limits")
                    }
                    if (openTransfers != null) {
                        var allowAdd by remember(initial) { mutableStateOf(false) }
                        androidx.compose.material3.FilterChip(selected = allowAdd, onClick = { allowAdd = !allowAdd },
                            enabled = !busy && jobReport == null, modifier = Modifier.heightIn(min = 48.dp),
                            label = { Text("Offer stopped Add for this session") })
                        if (allowAdd) Text("Choose this account in Add to send a public v1 document to an explicit folder. Each Add needs a separate review. All jobs must be stopped.")
                        OutlinedButton(enabled = !busy && jobReport == null, modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                if (job != null || result !== initial) return@OutlinedButton
                                error = null
                                val request = scope.launch(start = CoroutineStart.LAZY) {
                                    try {
                                        openTransfers(allowAdd)
                                    } catch (_: TimeoutCancellationException) {
                                        error = ClientInspectionFailure("The BiglyBT transfer read timed out.")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (failure: Exception) {
                                        error = ClientInspectionFailure("Cannot verify the whole BiglyBT list. Check for pending metadata, private, v2 or hybrid jobs, or changes to the queue.", failure)
                                    } finally { job = null }
                                }
                                job = request
                                request.start()
                            }) { Text("View in Transfers") }
                        Text("For this session only. Every job needs complete public v1 metadata. Chunks compares the reported magnet topics without saving links. Eligible downloads have a separate Start and Stop review in Details.")
                    }
                    Text("Reported WebUI hashes may be incomplete. Reopen this account for a fresh read.")
                } else {
                    Text(if (queueMode) "Read the full paused waiting queue using a temporary RPC secret."
                        else "Inspect this endpoint for the current session using temporary credentials.")
                    if (!queueMode) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        InspectableRemoteClient.entries.forEach { choice ->
                            FilterChip(selected = choice == client, onClick = {
                                if (choice != client) {
                                    client = choice
                                    endpoint = ""
                                    username = ""
                                    secret = ""
                                    clearReview()
                                }
                            }, enabled = !busy, label = { Text(choice.title) }, modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                    Text(client.versionHint, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(endpoint, { if (it.length <= 2048) { endpoint = it; clearReview() } },
                        label = { Text(if (client == InspectableRemoteClient.BITCOMET) "HTTPS WebUI root" else "HTTPS RPC address") }, enabled = !busy, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                    if (client != InspectableRemoteClient.ARIA2) OutlinedTextField(
                        username, { if (it.length <= 256) { username = it; clearReview() } },
                        label = { Text("WebUI username") }, enabled = !busy, singleLine = true
                    )
                    OutlinedTextField(secret, { if (it.length <= 512) { secret = it; clearReview() } },
                        label = { Text(if (client == InspectableRemoteClient.ARIA2) "RPC secret token" else "WebUI password") },
                        enabled = !busy, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                }
                if (busy) Text(if (result == null) "Reading authenticated inventory…" else "Reading the selected job…",
                    modifier = Modifier.semantics {
                    liveRegion = LiveRegionMode.Polite
                })
                error?.let { failure ->
                    val reviewedClient = client
                    val clipboard = rememberInformationClipboard(failure, sensitive = true) {
                        client == reviewedClient && error === failure && job == null
                    }
                    SelectableInformation(clipboard) {
                        Column {
                            Text(failure.message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            failure.transport?.let { Text(it) }
                        }
                    }
                    OutlinedButton(onClick = {
                        clipboard.copy(listOfNotNull(reviewedClient.title, failure.message, failure.transport).joinToString("\n"))
                    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Copy client inspection error")
                    }
                }
                result?.let { current ->
                    val open = jobReport
                    val authorized = { result === current && jobReport === open && job == null }
                    val queue = current.ariaQueue
                    when (open) {
                        is InspectedJobReport.Files -> InspectedFileResults(open, authorized) { jobReport = null }
                        is InspectedJobReport.Pieces -> InspectedPieceResults(open, authorized) { jobReport = null }
                        null -> if (queue != null) {
                            ReviewedAria2Queue(queue.first, queue.second, authorized)
                        } else {
                            val reviewedPage = page
                            val search = query
                            val clipboard = rememberInformationClipboard(Triple(current, reviewedPage, search), sensitive = true) {
                                authorized() && page == reviewedPage && query == search
                            }
                            ClientInspectionResults(current, clipboard, reviewedPage, onPage = { page = it },
                                search = search, onSearch = { query = it; page = 0 },
                                readFiles = if (busy) null else { row ->
                                    row.readFiles?.let { read ->
                                        inspectJob(current, { InspectedJobReport.Files(row, read()) },
                                            "Could not confirm the selected file list. Read the current inventory again.")
                                    }
                                }, readPieces = if (busy) null else { row ->
                                    row.readPieces?.let { read ->
                                        val selectedClient = client
                                        inspectJob(current, { InspectedJobReport.Pieces(row, read(), selectedClient) },
                                            "Could not confirm the selected piece layout. Read the current inventory again.")
                                    }
                                })
                        }
                    }
                }
            }
        },
        dismissButton = {
            OutlinedButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (queueMode) "Close aria2 queue" else if (busy) "Cancel inspection" else "Close inspection")
            }
        },
        confirmButton = {
            if (initial == null) OutlinedButton(onClick = {
                if (job != null) return@OutlinedButton
                val selected = client
                val credentials = RemoteCredentials(endpoint.trim(), username, secret)
                secret = ""
                clearReview()
                val read = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        result = load(selected, credentials)
                    } catch (_: TimeoutCancellationException) {
                        error = ClientInspectionFailure("The client did not answer before the inspection timed out.")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        error = ClientInspectionFailure(
                            if (failure is Aria2Rpc.MetadataReport) failure.explanation
                            else if (failure is Aria2Rpc.MetadataUnavailable) "Torrent metadata or its handoff could not be verified. Check the jobs in aria2."
                            else if (selected == InspectableRemoteClient.BITCOMET)
                                "Could not verify the complete XML list. Check the WebUI root and login. Only bounded lists with supported v1 tasks can be displayed."
                            else "Could not confirm this client. Check the HTTPS address, credentials and supported version.", failure)
                    } finally {
                        job = null
                    }
                }
                job = read
                read.start()
            }, enabled = !busy && endpoint.isNotBlank() && secret.isNotEmpty() &&
                (client == InspectableRemoteClient.ARIA2 || username.isNotBlank()),
                modifier = Modifier.heightIn(min = 48.dp)) { Text(if (queueMode) "Read aria2 queue" else "Read inventory") }
        }
    )
}

@Composable
private fun ClientInspectionResults(
    review: ClientInventoryReview,
    clipboard: InformationClipboard,
    page: Int,
    onPage: (Int) -> Unit,
    search: String, onSearch: (String) -> Unit,
    readFiles: ((ClientInventoryReview.Row) -> Unit)?,
    readPieces: ((ClientInventoryReview.Row) -> Unit)?
) {
    val pageSize = 12
    SelectableInformation(clipboard) {
        Column {
            Text(review.version, style = MaterialTheme.typography.titleMedium)
            Text("${review.rows.size} BitTorrent jobs")
            if (review.otherJobs > 0) Text("${review.otherJobs} other download jobs")
            if (review.rows.any { it.position != null }) review.positionContext?.let { Text(it) }
        }
    }
    val matches = remember(review, search) {
        review.rows.filter { it.name.contains(search, true) || it.reportedHash.contains(search, true) }
    }
    if (review.rows.size > 1) {
        OutlinedTextField(search, { onSearch(it.take(2048)) }, singleLine = true,
            label = { Text("Find by name or reported hash") })
        if (search.isNotEmpty()) OutlinedButton(onClick = { onSearch("") }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Clear inventory search")
        }
        Text(if (matches.isEmpty()) "No matching transfers" else
            "Showing ${page * pageSize + 1}–${minOf(matches.size, (page + 1) * pageSize)} of ${matches.size}",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    matches.drop(page * pageSize).take(pageSize).forEach { row ->
        SelectableInformation(clipboard) {
            Column(Modifier.testTag(ChunksSemantics.CONNECTION_INSPECTION_ROW)) {
                Text(row.name, style = MaterialTheme.typography.titleSmall)
                Text("${row.identityLabel} ${row.reportedHash}", style = MaterialTheme.typography.bodySmall)
                Text(row.bytes?.let { "$it bytes" } ?: "Size unavailable", style = MaterialTheme.typography.bodySmall)
                row.activity?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                row.position?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        OutlinedButton(onClick = { clipboard.copy(row.reportedHash) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Copy reported hash for ${row.name}")
        }
        if (row.readFiles != null && readFiles != null) {
            OutlinedButton(onClick = { readFiles(row) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Read files for ${row.name}")
            }
        }
        if (row.readPieces != null && readPieces != null) {
            OutlinedButton(onClick = { readPieces(row) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Check pieces for ${row.name}")
            }
        }
    }
    if (matches.size > pageSize) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { onPage(page - 1) }, enabled = page > 0, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Previous results")
        }
        OutlinedButton(onClick = { onPage(page + 1) }, enabled = (page + 1) * pageSize < matches.size,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Next results") }
    }
}

private enum class ReportFiles(val title: String) {
    ALL("All files"), WANTED("Wanted"), SKIPPED("Skipped"), INCOMPLETE("Incomplete wanted")
}

@Composable
private fun InspectedFileResults(review: InspectedJobReport.Files, authorized: () -> Boolean,
    close: (() -> Unit)? = null) {
    var page by remember(review) { mutableStateOf(0) }
    val pageSize = 4
    val start = page * pageSize
    var query by remember(review) { mutableStateOf("") }
    var filter by remember(review) { mutableStateOf(ReportFiles.ALL) }
    val matches = remember(review, query, filter) {
        review.files.filter { file ->
            file.path.contains(query, ignoreCase = true) && when (filter) {
                ReportFiles.ALL -> true
                ReportFiles.WANTED -> file.wanted
                ReportFiles.SKIPPED -> !file.wanted
                ReportFiles.INCOMPLETE -> file.wanted && file.completedBytes < file.sizeBytes
            }
        }
    }
    val displayed = matches.drop(start).take(pageSize)
    val report = displayed.joinToString("\n\n") {
        "${it.path}\n${it.completedBytes} of ${it.sizeBytes} bytes reported · " +
            if (!it.wanted) "Skipped" else "Wanted" + (it.priority?.let { level ->
                " · ${AddFileChoices.priorityLabel(level)} priority"
            } ?: "")
    }
    val clipboard = rememberInformationClipboard(review to displayed, sensitive = true) {
        page * pageSize == start && authorized()
    }
    Text("Files for ${review.row.name}", style = MaterialTheme.typography.titleSmall)
    if (review.files.size > pageSize) {
        OutlinedTextField(query, { query = it.take(4096); page = 0 }, singleLine = true,
            label = { Text("Search reported paths") })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReportFiles.entries.forEach { option ->
                FilterChip(selected = option == filter, onClick = { filter = option; page = 0 },
                    label = { Text(option.title) }, modifier = Modifier.heightIn(min = 48.dp))
            }
            if (query.isNotEmpty()) OutlinedButton(onClick = { query = ""; page = 0 },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear path search") }
        }
    }
    val status = when {
        matches.isEmpty() -> "No matching files"
        matches.size == review.files.size -> "Files ${start + 1}–${start + displayed.size} of ${matches.size}"
        else -> "Matches ${start + 1}–${start + displayed.size} of ${matches.size} · ${review.files.size} files total"
    }
    Text(status, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (displayed.isNotEmpty()) {
        SelectableInformation(clipboard) { Text(report) }
        OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Copy displayed file facts")
        }
    }
    if (matches.size > pageSize) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { page-- }, enabled = page > 0, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Previous files")
        }
        OutlinedButton(onClick = { page++ }, enabled = start + pageSize < matches.size,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Next files") }
    }
    if (close != null) OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to inventory") }
}

@Composable
private fun InspectedPieceResults(review: InspectedJobReport.Pieces, authorized: () -> Boolean,
    close: (() -> Unit)? = null) {
    val pieces = review.pieces
    var page by remember(review) { mutableStateOf(0) }
    val displayed = page
    val report = buildList {
        add("${review.client.title} pieces for ${review.row.name}")
        add("Total pieces · ${pieces.total}")
        add("Nominal piece size · ${pieces.nominalPieceBytes} bytes")
        val present = pieces.present
        if (present == null) {
            val reporter = if (review.client == InspectableRemoteClient.BIGLYBT) "XMWebUI" else review.client.title
            add("$reporter supplied no piece presence data for this job")
        } else {
            add("Reported present · $present of ${pieces.total}")
            val range = pieces.range(displayed)
            add("Pieces ${range.first}–${range.last} · numbered from 1")
            fun positions(reported: Boolean) = pieces.positions(displayed, reported).joinToString(", ").ifEmpty { "none" }
            add("Reported present · ${positions(true)}")
            add("Not reported present · ${positions(false)}")
            add("This sample does not distinguish partial, skipped or unavailable pieces.")
        }
    }.joinToString("\n")
    val clipboard = rememberInformationClipboard(review to displayed, sensitive = true) {
        page == displayed && authorized()
    }
    SelectableInformation(clipboard) { Text(report) }
    if (pieces.present != null && pieces.lastPage > 0) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fun go(target: Int) {
                if (page == displayed && target in 0..pieces.lastPage && authorized()) page = target
            }
            OutlinedButton(onClick = { go(0) }, enabled = displayed > 0) { Text("First pieces") }
            OutlinedButton(onClick = { go(displayed - 1) }, enabled = displayed > 0) { Text("Previous pieces") }
            OutlinedButton(onClick = { go(displayed + 1) }, enabled = displayed < pieces.lastPage) { Text("Next pieces") }
            OutlinedButton(onClick = { go(pieces.lastPage) }, enabled = displayed < pieces.lastPage) { Text("Last pieces") }
            pieces.nextGapPage(displayed)?.let { gap ->
                OutlinedButton(onClick = { go(gap) }) { Text("Next page with gaps") }
            }
        }
    }
    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Copy displayed piece report")
    }
    if (close != null) OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to inventory") }
}

/** Details uses the same bounded reports as one-shot inspection. Leaving this registration drops the read. */
@Composable
internal fun AriaRegistrationReports(registration: Aria2Rpc.RegistrationRead, torrent: Aria2Rpc.Torrent,
    ownerCurrent: () -> Boolean) {
    if (torrent.state == Aria2Rpc.State.ACTIVE && !torrent.metadataPending)
        AriaPeerActivity(registration, torrent, ownerCurrent)
    val row = ClientInventoryReview.Row(torrent.name, "Reported BitTorrent info hash", torrent.infoHash,
        torrent.totalBytes, readFiles = if (registration.canReadFiles(torrent)) ({
            registration.files(torrent).map {
                ClientInventoryReview.FileFact(it.path, it.sizeBytes, it.completedBytes, it.wanted)
            }
        }) else null, readPieces = if (registration.canReadPieces(torrent)) ({ registration.pieces(torrent) }) else null)
    RegistrationReports(registration, row, InspectableRemoteClient.ARIA2, ownerCurrent) {
        val latest = registration.refresh().torrents.singleOrNull { it.infoHash == torrent.infoHash }
        latest != null && registration.snapshot.torrents.any { it === torrent } &&
            latest.gid == torrent.gid && latest.name == torrent.name &&
            latest.reportedDirectory == torrent.reportedDirectory && latest.totalBytes == torrent.totalBytes
    }
}

@Composable
internal fun BiglyRegistrationReports(reports: BiglyBtRpc.Reports, job: BiglyBtRpc.Job, aliasScope: String,
    ownerCurrent: () -> Boolean) {
    val row = ClientInventoryReview.Row(job.name, "Reported BitTorrent info hash", job.reportedHash,
        job.totalBytes, readFiles = {
            withTimeout(45_000) {
                reports.files(job).map {
                    ClientInventoryReview.FileFact(it.path, it.sizeBytes, it.completedBytes, it.wanted, it.priority)
                }
            }
        }, readPieces = { withTimeout(45_000) { reports.pieces(job) } })
    if (job.catalogIdentity != null && job.lifecycleState in setOf(io.github.gamesbyian.chunks.rpc.ClientRunState.DOWNLOADING,
            io.github.gamesbyian.chunks.rpc.ClientRunState.SEEDING)) BiglyPeerActivity(reports, job, ownerCurrent)
    io.github.gamesbyian.chunks.snapshots.BiglyPublicSnapshot(reports, job, aliasScope, ownerCurrent)
    RegistrationReports(reports, row, InspectableRemoteClient.BIGLYBT, ownerCurrent) {
        val hash = job.catalogIdentity?.v1
        hash != null && job.reportedHash.equals(hash, true) && reports.refresh(job).catalogIdentity == job.catalogIdentity
    }
}

@Composable
private fun RegistrationReports(registration: Any, row: ClientInventoryReview.Row, client: InspectableRemoteClient,
    ownerCurrent: () -> Boolean, verifyRegistration: suspend () -> Boolean) {
    val policy = TransferPrivacyPolicyStore.revision
    val epoch = TransferPrivacyRuntime.lifecycleRevision
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current by rememberUpdatedState(ownerCurrent)
    key(registration, row.reportedHash, policy, epoch) {
        val ticket = remember { RemoteCredentialLock.capture() }
        val scope = rememberCoroutineScope()
        var report by remember { mutableStateOf<InspectedJobReport?>(null) }
        var busy by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        fun authorized() = current() && RemoteCredentialLock.current(ticket) &&
            lifecycle.currentState == Lifecycle.State.RESUMED && policy == TransferPrivacyPolicyStore.revision &&
            epoch == TransferPrivacyRuntime.lifecycleRevision
        fun read(files: Boolean) {
            if (busy || !authorized()) return
            busy = true
            report = null
            failed = false
            scope.launch {
                try {
                    val result = if (files) InspectedJobReport.Files(row, requireNotNull(row.readFiles)())
                        else InspectedJobReport.Pieces(row, requireNotNull(row.readPieces)(), client)
                    if (authorized()) report = result
                } catch (_: TimeoutCancellationException) {
                    failed = true
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    failed = true
                } finally {
                    busy = false
                }
            }
        }
        val open = report
        val stillOpen = { authorized() && report === open }
        // Keep the Details row stable. Reports can extend past the lazy viewport,
        // but the dismiss action must stay reachable independently of their length.
        if (open != null && stillOpen()) {
            AlertDialog(
                onDismissRequest = { report = null },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        when (open) {
                            is InspectedJobReport.Files -> InspectedFileResults(open, stillOpen)
                            is InspectedJobReport.Pieces -> InspectedPieceResults(open, stillOpen)
                        }
                    }
                },
                confirmButton = {
                    OutlinedButton(onClick = { report = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (open is InspectedJobReport.Files) "Close file report" else "Close piece report")
                    }
                }
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (row.readFiles != null) OutlinedButton(onClick = { read(true) },
                enabled = !busy && open == null, modifier = Modifier.heightIn(min = 48.dp)) { Text("Read ${client.title} files") }
            if (row.readPieces != null) OutlinedButton(onClick = { read(false) },
                enabled = !busy && open == null, modifier = Modifier.heightIn(min = 48.dp)) { Text("Read ${client.title} pieces") }
        }
        val source = when (client) {
            InspectableRemoteClient.ARIA2 -> SnapshotManifestV1.Source.ARIA2
            InspectableRemoteClient.BIGLYBT -> SnapshotManifestV1.Source.BIGLYBT
            else -> null
        }
        // Paused aria2 registrations can have metadata but no allocation yet.
        // Size is checked for stability during refresh, never exported or inferred.
        if (source != null && row.reportedHash.any { it != '0' })
            SelectedClientInventory(source, client.title, row.name, row.reportedHash,
                !busy && open == null, { authorized() && !busy && report == null }, verifyRegistration)
        if (busy || failed) Text(if (busy) "Reading this transfer on ${client.title}…"
            else "Could not confirm this report. Refresh the transfer and check the connection.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
