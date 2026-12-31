package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.rpc.lifecycleState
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class InspectableRemoteClient(private val titleMessage: Message, private val versionHintMessage: Message) {
    BIGLYBT(message("common.biglybt", "BiglyBT"), message("additional_client_inspection.biglybt_4_2_0_0_with_xmwebui", "BiglyBT 4.2.0.0 with XMWebUI 1.3.3")),
    ARIA2(Message { "aria2" }, message("additional_client_inspection.aria2_1_37_0_with_bittorrent_enabled", "aria2 1.37.0 with BitTorrent enabled")),
    BITCOMET(message("additional_client_inspection.bitcomet", "BitComet"), message("additional_client_inspection.webui_root_tested_with_2_23_1",
        "WebUI root, tested with 2.23.1. Read-only XML. Use WebUI credentials, never a mobile token."));
    val title: String get() = titleMessage.text
    val versionHint: String get() = versionHintMessage.text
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
                ClientInventoryReview(tr("additional_client_inspection.biglybt_xmwebui",
                    "BiglyBT {engineVersion} · XMWebUI {webUiVersion}",
                    result.engineVersion, result.webUiVersion),
                    result.jobs.map { job ->
                        val readFiles: (suspend () -> List<ClientInventoryReview.FileFact>)? =
                            if (job.metadataKnown && job.totalBytes != null && job.reportedDirectory != null) {
                                {
                                    rpc.inspectFiles(job).map {
                                        ClientInventoryReview.FileFact(it.path, it.sizeBytes, it.completedBytes, it.wanted, it.priority)
                                    }
                                }
                            } else null
                        ClientInventoryReview.Row(job.name, tr("additional_client_inspection.reported_webui_hash", "Reported WebUI hash"), job.reportedHash, job.totalBytes,
                            job.queuePosition?.let { position -> tr("additional_client_inspection.native_queue_position_of",
                                "Native queue position {position} of {jobsCount}",
                                position, result.jobs.size) },
                            readFiles, readPieces = if (readFiles != null && (job.totalBytes ?: 0) > 0) {
                                { rpc.inspectPieces(job) }
                            } else null, activity = buildList {
                                if (!job.metadataKnown) add(tr("additional_client_inspection.metadata_pending", "Metadata pending"))
                                if (job.selectedCompletedBytes != null && job.selectedBytes != null)
                                    add(tr("additional_client_inspection.of_selected_bytes_reported_complete",
                                        "{selectedCompletedBytes} of {selectedBytes} selected bytes reported complete",
                                        job.selectedCompletedBytes, job.selectedBytes))
                                job.downloadBytesPerSecond?.let { add(tr("additional_client_inspection.down_b_s", "Down {value} B/s", it)) }
                                job.uploadBytesPerSecond?.let { add("Up $it B/s") }
                            }.joinToString(" · ").ifEmpty { null })
                    }, positionContext = tr("additional_client_inspection.positions_are_from_the_full_native_list",
                        "Positions are from the full native list, including jobs awaiting metadata."))
            }
            InspectableRemoteClient.BITCOMET -> {
                val inventory = BitCometInventory.inspect(credentials)
                ClientInventoryReview(tr("additional_client_inspection.bitcomet_webui_xml_inventory_version_not_reported",
                    "BitComet WebUI · XML inventory · Version not reported"),
                    inventory.tasks.map { task ->
                        ClientInventoryReview.Row(task.name, tr("additional_client_inspection.reported_v1_hash", "Reported v1 hash"), task.hash, task.size,
                            if (task.running) tr("additional_client_inspection.reported_running", "Reported running") else tr("additional_client_inspection.activity_unconfirmed",
                                "Activity unconfirmed"),
                            activity = buildList {
                                task.progressPermille?.let { add(tr("additional_client_inspection.reported_progress",
                                    "Reported progress {value}.{value2}%",
                                    it / 10, it % 10)) }
                                task.downloadedBytes?.let { add(tr("additional_client_inspection.bytes_downloaded",
                                    "{value} bytes downloaded",
                                    it)) }
                            }.joinToString(" · ").ifEmpty { null })
                    }, inventory.others, tr("additional_client_inspection.reported_hashes_are_for_inspection_only_no",
                        "Reported hashes are for inspection only. No saved account or commands."))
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
                        ClientInventoryReview.Row(torrent.name, tr("additional_client_inspection.reported_bittorrent_info_hash",
                            "Reported BitTorrent info hash"), torrent.infoHash, torrent.totalBytes,
                            torrent.waitingPosition?.let { position -> tr("additional_client_inspection.native_waiting_position_of",
                                "Native waiting position {position} of {waitingCount}",
                                position, result.waitingCount) },
                            readFiles, readPieces = if (rpc.canInspectPieces(torrent)) {
                                { rpc.inspectPieces(torrent) }
                            } else null, activity = if (torrent.metadataPending) tr("additional_client_inspection.metadata_pending",
                                "Metadata pending") else
                                tr("additional_client_inspection.bytes_reported_complete_bytes_uploaded_down_b",
                                    "{completedBytes} bytes reported complete · {uploadedBytes} bytes uploaded\nDown " +
                                    "{downloadBytesPerSecond} B/s · Up {uploadBytesPerSecond} B/s",
                                    torrent.completedBytes, torrent.uploadedBytes, torrent.downloadBytesPerSecond, torrent.uploadBytesPerSecond))
                    },
                    result.nonTorrentCount, tr("additional_client_inspection.positions_are_from_the_full_waiting_list",
                        "Positions are from the full waiting list, including other download types."))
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
    ToolGroup(tr("additional_client_inspection.read_only_checks", "Read-only checks")) {
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { open = true }, modifier = place) {
                GlyphLabel(R.drawable.chunks_glyph_scan, tr("additional_client_inspection.inspect_an_additional_client",
                    "Inspect an additional client"))
            }
            OutlinedButton(onClick = { queueClient = InspectableRemoteClient.ARIA2 },
                modifier = place) {
                GlyphLabel(R.drawable.chunks_glyph_bulk_select, tr("common.review_aria2_queue", "Review aria2 queue"))
            }
            OutlinedButton(onClick = { queueClient = InspectableRemoteClient.BIGLYBT },
                modifier = place) {
                GlyphLabel(R.drawable.chunks_glyph_bulk_select, tr("common.review_biglybt_queue", "Review BiglyBT queue"))
            }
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
        val previous = job
        job = null
        previous?.cancel()
        secret = ""
        clearReview()
        close()
    }

    fun runInspection(timeout: String, failure: (Exception) -> String,
                      work: suspend (current: () -> Boolean) -> Unit) {
        if (job != null) return
        error = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.ensureActive()
            val owner = coroutineContext.job
            job = owner
            fun current() = job === owner && owner.isActive
            try {
                work(::current)
            } catch (_: TimeoutCancellationException) {
                if (current()) error = ClientInspectionFailure(timeout)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (cause: Exception) {
                if (current()) error = ClientInspectionFailure(failure(cause), cause)
            } finally {
                if (job === owner) job = null
            }
        }
    }

    fun inspectJob(review: ClientInventoryReview, read: suspend () -> InspectedJobReport, failed: String) {
        if (job != null || result !== review) return
        jobReport = null
        runInspection(tr("additional_client_inspection.the_client_did_not_answer_before_the",
            "The client did not answer before the selected job inspection timed out."), { failed }) { current ->
            val found = withTimeout(40_000L) { read() }
            if (current() && result === review) jobReport = found
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dismiss() }
    ReviewableAlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(if (queueMode) tr("common.review_aria2_queue", "Review aria2 queue") else tr("additional_client_inspection.read_only_client_inspection",
            "Read-only client inspection")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (initial != null) {
                    Text(requireNotNull(connectedNotice))
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        if (openOrder != null) OutlinedButton(onClick = openOrder,
                            enabled = !busy && jobReport == null, modifier = place) {
                            Text(tr("additional_client_inspection.open_biglybt_queue_order", "Open BiglyBT queue order"))
                        }
                        if (openLimits != null) OutlinedButton(onClick = openLimits,
                            enabled = !busy && jobReport == null, modifier = place) {
                            Text(tr("additional_client_inspection.open_biglybt_client_settings", "Open BiglyBT client settings"))
                        }
                    }
                    if (openTransfers != null) {
                        var allowAdd by remember(initial) { mutableStateOf(false) }
                        androidx.compose.material3.FilterChip(selected = allowAdd, onClick = { allowAdd = !allowAdd },
                            enabled = !busy && jobReport == null, modifier = Modifier.heightIn(min = 48.dp),
                            label = { Text(tr("additional_client_inspection.offer_stopped_add_for_this_session",
                                "Offer stopped Add for this session")) })
                        if (allowAdd) Text(tr("additional_client_inspection.choose_this_account_in_add_to_send",
                            "Choose this account in Add to send a public v1 document to an explicit folder. Each Add needs a separate " +
                            "review. All jobs must be stopped."))
                        OutlinedButton(enabled = !busy && jobReport == null, modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                if (job != null || result !== initial) return@OutlinedButton
                                runInspection(tr("additional_client_inspection.the_biglybt_transfer_read_timed_out",
                                    "The BiglyBT transfer read timed out."), {
                                    tr("additional_client_inspection.cannot_verify_the_whole_biglybt_list_check",
                                        "Cannot verify the whole BiglyBT list. Check for pending metadata, private, v2 or hybrid " +
                                        "jobs, or changes to the queue.")
                                }) { openTransfers(allowAdd) }
                            }) { Text(tr("additional_client_inspection.view_in_transfers", "View in Transfers")) }
                        Text(tr("additional_client_inspection.for_this_session_only_every_job_needs",
                            "For this session only. Every job needs complete public v1 metadata. Chunks compares the reported magnet " +
                            "topics without saving links. Eligible downloads have a separate Start and Stop review in Details."))
                    }
                    Text(tr("additional_client_inspection.reported_webui_hashes_may_be_incomplete_reopen",
                        "Reported WebUI hashes may be incomplete. Reopen this account for a fresh read."))
                } else {
                    Text(if (queueMode) tr("additional_client_inspection.read_the_full_paused_waiting_queue_using",
                        "Read the full paused waiting queue using a temporary RPC secret.")
                        else tr("additional_client_inspection.inspect_this_endpoint_for_the_current_session",
                            "Inspect this endpoint for the current session using temporary credentials."))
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
                        label = { Text(if (client == InspectableRemoteClient.BITCOMET) tr("additional_client_inspection.https_webui_root",
                            "HTTPS WebUI root") else tr("common.https_rpc_address",
                            "HTTPS RPC address")) }, enabled = !busy, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                    if (client != InspectableRemoteClient.ARIA2) OutlinedTextField(
                        username, { if (it.length <= 256) { username = it; clearReview() } },
                        label = { Text(tr("common.webui_username", "WebUI username")) }, enabled = !busy, singleLine = true
                    )
                    SecurePasswordInput(secret, { if (it.length <= 512) { secret = it; clearReview() } },
                        label = if (client == InspectableRemoteClient.ARIA2) tr("additional_client_inspection.rpc_secret_token",
                            "RPC secret token") else tr("common.webui_password",
                            "WebUI password"),
                        enabled = !busy)
                }
                if (busy) Text(if (result == null) tr("additional_client_inspection.reading_authenticated_inventory",
                    "Reading authenticated inventory…") else tr("additional_client_inspection.reading_the_selected_job",
                    "Reading the selected job…"),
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
                        Text(tr("additional_client_inspection.copy_client_inspection_error", "Copy client inspection error"))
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
                                            tr("additional_client_inspection.could_not_confirm_the_selected_file_list",
                                                "Could not confirm the selected file list. Read the current inventory again."))
                                    }
                                }, readPieces = if (busy) null else { row ->
                                    row.readPieces?.let { read ->
                                        val selectedClient = client
                                        inspectJob(current, { InspectedJobReport.Pieces(row, read(), selectedClient) },
                                            tr("additional_client_inspection.could_not_confirm_the_selected_piece_layout",
                                                "Could not confirm the selected piece layout. Read the current inventory again."))
                                    }
                                })
                        }
                    }
                }
            }
        },
        dismissButton = {
            OutlinedButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (queueMode) tr("additional_client_inspection.close_aria2_queue", "Close aria2 queue") else if (busy) tr("common.cancel_inspection", "Cancel inspection") else tr("additional_client_inspection.close_inspection",
                    "Close inspection"))
            }
        },
        confirmButton = {
            if (initial == null) OutlinedButton(onClick = {
                if (job != null) return@OutlinedButton
                val selected = client
                val credentials = RemoteCredentials(endpoint.trim(), username, secret)
                secret = ""
                clearReview()
                runInspection(tr("additional_client_inspection.the_client_did_not_answer_before_the_2",
                    "The client did not answer before the inspection timed out."), { failure ->
                    when {
                        failure is Aria2Rpc.MetadataReport -> failure.explanation
                        failure is Aria2Rpc.MetadataUnavailable ->
                            tr("additional_client_inspection.torrent_metadata_or_its_handoff_could_not",
                                "Torrent metadata or its handoff could not be verified. Check the jobs in aria2.")
                        selected == InspectableRemoteClient.BITCOMET ->
                            tr("additional_client_inspection.could_not_verify_the_complete_xml_list",
                                "Could not verify the complete XML list. Check the WebUI root and login. Only bounded lists with " +
                                "supported v1 tasks can be displayed.")
                        else -> tr("additional_client_inspection.could_not_confirm_this_client_check_the",
                            "Could not confirm this client. Check the HTTPS address, credentials and supported version.")
                    }
                }) { current ->
                    val found = load(selected, credentials)
                    if (current()) result = found
                }
            }, enabled = !busy && endpoint.isNotBlank() && secret.isNotEmpty() &&
                (client == InspectableRemoteClient.ARIA2 || username.isNotBlank()),
                modifier = Modifier.heightIn(min = 48.dp)) { Text(if (queueMode) tr("additional_client_inspection.read_aria2_queue",
                    "Read aria2 queue") else tr("common.read_inventory",
                    "Read inventory")) }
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
    val positionContext = remember(review) { review.positionContext?.takeIf { review.rows.any { it.position != null } } }
    SelectableInformation(clipboard) {
        Column {
            Text(review.version, style = MaterialTheme.typography.titleMedium)
            Text(tr("additional_client_inspection.bittorrent_jobs", "{rowsCount} BitTorrent jobs", review.rows.size))
            if (review.otherJobs > 0) Text(tr("additional_client_inspection.other_download_jobs",
                "{otherJobs} other download jobs",
                review.otherJobs))
            positionContext?.let { Text(it) }
        }
    }
    val matches = remember(review, search) {
        if (search.isEmpty()) review.rows
        else review.rows.filter { it.name.contains(search, true) || it.reportedHash.contains(search, true) }
    }
    if (review.rows.size > 1) {
        OutlinedTextField(search, { onSearch(it.take(2048)) }, singleLine = true,
            label = { Text(tr("additional_client_inspection.find_by_name_or_reported_hash", "Find by name or reported hash")) })
        if (search.isNotEmpty()) OutlinedButton(onClick = { onSearch("") }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("additional_client_inspection.clear_inventory_search", "Clear inventory search"))
        }
        Text(if (matches.isEmpty()) tr("additional_client_inspection.no_matching_transfers", "No matching transfers") else
            tr("common.showing_of",
                "Showing {page}–{minOf} of {matchesCount}",
                page * pageSize + 1, minOf(matches.size, (page + 1) * pageSize), matches.size),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    val start = (page * pageSize).coerceAtMost(matches.size)
    val end = (start + pageSize).coerceAtMost(matches.size)
    for (row in matches.subList(start, end)) {
        SelectableInformation(clipboard) {
            Column(Modifier.testTag(ChunksSemantics.CONNECTION_INSPECTION_ROW)) {
                Text(row.name, style = MaterialTheme.typography.titleSmall)
                Text("${row.identityLabel} ${row.reportedHash}", style = MaterialTheme.typography.bodySmall)
                Text(row.bytes?.let { tr("common.bytes", "{value} bytes", it) } ?: tr("additional_client_inspection.size_unavailable", "Size unavailable"), style = MaterialTheme.typography.bodySmall)
                row.activity?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                row.position?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        OutlinedButton(onClick = { clipboard.copy(row.reportedHash) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("additional_client_inspection.copy_reported_hash_for", "Copy reported hash for {rowName}", row.name))
        }
        if (row.readFiles != null && readFiles != null) {
            OutlinedButton(onClick = { readFiles(row) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("additional_client_inspection.read_files_for", "Read files for {rowName}", row.name))
            }
        }
        if (row.readPieces != null && readPieces != null) {
            OutlinedButton(onClick = { readPieces(row) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("additional_client_inspection.check_pieces_for", "Check pieces for {rowName}", row.name))
            }
        }
    }
    if (matches.size > pageSize) ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { onPage(page - 1) }, enabled = page > 0, modifier = place) {
            Text(tr("common.previous_results", "Previous results"))
        }
        OutlinedButton(onClick = { onPage(page + 1) }, enabled = (page + 1) * pageSize < matches.size,
            modifier = place) { Text(tr("common.next_results", "Next results")) }
    }
}

private enum class ReportFiles(private val titleMessage: Message) {
    ALL(message("additional_client_inspection.all_files", "All files")), WANTED(message("common.wanted", "Wanted")), SKIPPED(message("common.skipped", "Skipped")), INCOMPLETE(message("additional_client_inspection.incomplete_wanted",
        "Incomplete wanted"));
    val title: String get() = titleMessage.text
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
        if (query.isEmpty() && filter == ReportFiles.ALL) review.files
        else review.files.filter { file ->
            file.path.contains(query, ignoreCase = true) && when (filter) {
                ReportFiles.ALL -> true
                ReportFiles.WANTED -> file.wanted
                ReportFiles.SKIPPED -> !file.wanted
                ReportFiles.INCOMPLETE -> file.wanted && file.completedBytes < file.sizeBytes
            }
        }
    }
    val first = start.coerceAtMost(matches.size)
    val end = (first + pageSize).coerceAtMost(matches.size)
    val displayed = matches.subList(first, end)
    val report = displayed.joinToString("\n\n") {
        tr("additional_client_inspection.of_bytes_reported",
            "{path}\n{completedBytes} of {sizeBytes} bytes reported · {detail}",
            it.path, it.completedBytes, it.sizeBytes, if (!it.wanted) tr("common.skipped", "Skipped") else tr("additional_client_inspection.wanted", "Wanted{priority}", (it.priority?.let { level ->
                tr("additional_client_inspection.priority", " · {level} priority", AddFileChoices.priorityLabel(level))
            } ?: "")))
    }
    val reviewedQuery = query
    val reviewedFilter = filter
    val clipboard = rememberInformationClipboard(review to displayed, sensitive = true) {
        page * pageSize == start && query == reviewedQuery && filter == reviewedFilter && authorized()
    }
    Text(tr("additional_client_inspection.files_for", "Files for {rowName}", review.row.name), style = MaterialTheme.typography.titleSmall)
    if (review.files.size > pageSize) {
        OutlinedTextField(query, { query = it.take(4096); page = 0 }, singleLine = true,
            label = { Text(tr("additional_client_inspection.search_reported_paths", "Search reported paths")) })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReportFiles.entries.forEach { option ->
                FilterChip(selected = option == filter, onClick = { filter = option; page = 0 },
                    label = { Text(option.title) }, modifier = Modifier.heightIn(min = 48.dp))
            }
            if (query.isNotEmpty()) OutlinedButton(onClick = { query = ""; page = 0 },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("additional_client_inspection.clear_path_search", "Clear path search")) }
        }
    }
    val status = when {
        matches.isEmpty() -> tr("common.no_matching_files", "No matching files")
        matches.size == review.files.size -> tr("additional_client_inspection.files_of",
            "Files {start}–{start2} of {matchesCount}",
            start + 1, start + displayed.size, matches.size)
        else -> tr("additional_client_inspection.matches_of_files_total",
            "Matches {start}–{start2} of {matchesCount} · {filesCount} files total",
            start + 1, start + displayed.size, matches.size, review.files.size)
    }
    Text(status, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (displayed.isNotEmpty()) {
        SelectableInformation(clipboard) { Text(report) }
        OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("additional_client_inspection.copy_displayed_file_facts", "Copy displayed file facts"))
        }
    }
    if (matches.size > pageSize) ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { page-- }, enabled = page > 0, modifier = place) {
            Text(tr("common.previous_files", "Previous files"))
        }
        OutlinedButton(onClick = { page++ }, enabled = start + pageSize < matches.size,
            modifier = place) { Text(tr("common.next_files", "Next files")) }
    }
    if (close != null) OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back_to_inventory",
        "Back to inventory")) }
}

@Composable
private fun InspectedPieceResults(review: InspectedJobReport.Pieces, authorized: () -> Boolean,
    close: (() -> Unit)? = null) {
    val pieces = review.pieces
    var page by remember(review) { mutableStateOf(0) }
    val displayed = page
    val report = buildList {
        add(tr("additional_client_inspection.pieces_for", "{clientTitle} pieces for {rowName}", review.client.title, review.row.name))
        add(tr("additional_client_inspection.total_pieces", "Total pieces · {total}", pieces.total))
        add(tr("additional_client_inspection.nominal_piece_size_bytes",
            "Nominal piece size · {nominalPieceBytes} bytes",
            pieces.nominalPieceBytes))
        val present = pieces.present
        if (present == null) {
            val reporter = if (review.client == InspectableRemoteClient.BIGLYBT) tr("additional_client_inspection.xmwebui", "XMWebUI") else review.client.title
            add(tr("additional_client_inspection.supplied_no_piece_presence_data_for_this",
                "{reporter} supplied no piece presence data for this job",
                reporter))
        } else {
            add(tr("additional_client_inspection.reported_present_of", "Reported present · {present} of {total}", present, pieces.total))
            val range = pieces.range(displayed)
            add(tr("additional_client_inspection.pieces_numbered_from_1",
                "Pieces {rangeFirst}–{rangeLast} · numbered from 1",
                range.first, range.last))
            fun positions(reported: Boolean) = pieces.positions(displayed, reported).joinToString(", ").ifEmpty { "none" }
            add(tr("additional_client_inspection.reported_present", "Reported present · {positions}", positions(true)))
            add(tr("additional_client_inspection.not_reported_present", "Not reported present · {positions}", positions(false)))
            add(tr("additional_client_inspection.this_sample_does_not_distinguish_partial_skipped",
                "This sample does not distinguish partial, skipped or unavailable pieces."))
        }
    }.joinToString("\n")
    val clipboard = rememberInformationClipboard(review to displayed, sensitive = true) {
        page == displayed && authorized()
    }
    SelectableInformation(clipboard) { Text(report) }
    if (pieces.present != null) Text(remotePieceBasis(review.client.title), style = MaterialTheme.typography.bodySmall)
    if (pieces.present != null && pieces.lastPage > 0) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fun go(target: Int) {
                if (page == displayed && target in 0..pieces.lastPage && authorized()) page = target
            }
            OutlinedButton(onClick = { go(0) }, enabled = displayed > 0) { Text(tr("additional_client_inspection.first_pieces",
                "First pieces")) }
            OutlinedButton(onClick = { go(displayed - 1) }, enabled = displayed > 0) { Text(tr("additional_client_inspection.previous_pieces",
                "Previous pieces")) }
            OutlinedButton(onClick = { go(displayed + 1) }, enabled = displayed < pieces.lastPage) { Text(tr("additional_client_inspection.next_pieces",
                "Next pieces")) }
            OutlinedButton(onClick = { go(pieces.lastPage) }, enabled = displayed < pieces.lastPage) { Text(tr("additional_client_inspection.last_pieces",
                "Last pieces")) }
            pieces.nextGapPage(displayed)?.let { gap ->
                OutlinedButton(onClick = { go(gap) }) { Text(tr("additional_client_inspection.next_page_with_gaps", "Next page with gaps")) }
            }
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) {
            Text(tr("additional_client_inspection.copy_displayed_piece_report", "Copy displayed piece report"))
        }
        if (close != null) OutlinedButton(onClick = close, modifier = place) { Text(tr("common.back_to_inventory", "Back to inventory")) }
    }
}

/** Details uses the same bounded reports as one-shot inspection. Leaving this registration drops the read. */
@Composable
internal fun AriaRegistrationReports(registration: Aria2Rpc.RegistrationRead, torrent: Aria2Rpc.Torrent,
    ownerCurrent: () -> Boolean) {
    if (torrent.state == Aria2Rpc.State.ACTIVE && !torrent.metadataPending)
        AriaPeerActivity(registration, torrent, ownerCurrent)
    val row = ClientInventoryReview.Row(torrent.name, tr("additional_client_inspection.reported_bittorrent_info_hash",
        "Reported BitTorrent info hash"), torrent.infoHash,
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
    val row = ClientInventoryReview.Row(job.name, tr("additional_client_inspection.reported_bittorrent_info_hash",
        "Reported BitTorrent info hash"), job.reportedHash,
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
            ReviewableAlertDialog(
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
                        Text(if (open is InspectedJobReport.Files) tr("additional_client_inspection.close_file_report", "Close file report") else tr("additional_client_inspection.close_piece_report",
                            "Close piece report"))
                    }
                }
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (row.readFiles != null) OutlinedButton(onClick = { read(true) },
                enabled = !busy && open == null, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("additional_client_inspection.read_files",
                    "Read {clientTitle} files",
                    client.title)) }
            if (row.readPieces != null) OutlinedButton(onClick = { read(false) },
                enabled = !busy && open == null, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("additional_client_inspection.read_pieces",
                    "Read {clientTitle} pieces",
                    client.title)) }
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
        if (busy || failed) Text(if (busy) tr("additional_client_inspection.reading_this_transfer_on",
            "Reading this transfer on {clientTitle}…",
            client.title)
            else tr("additional_client_inspection.could_not_confirm_this_report_refresh_the",
                "Could not confirm this report. Refresh the transfer and check the connection."),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
