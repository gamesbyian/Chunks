package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.QBittorrentClient.WantedPriority
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.receiptHash
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun QBittorrentRunControl(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity, active: Boolean?,
    refresh: () -> Unit, ownerCurrent: () -> Boolean, documentPicker: QBittorrentDocumentPicker?, stopLookup: Boolean = false,
    /** A stopped magnet that has no metadata yet. */ startLookup: Boolean = false,
    copyOwner: DetailCopyOwner? = null, fileCheck: ClientFileCheckState? = null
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
                        else -> tr("q_bittorrent_run_control.could_not_confirm_this_registration_no_request",
                            "Could not confirm this registration. No request was retried.")
                    }
                    if (latest()) refresh()
                } finally { busy = false }
            }
        }) { Text(tr("q_bittorrent_run_control.check_without_retrying", "Check {kindLabel} without retrying", receipt.ticket.kind.label)) }
    } else if (stopLookup || startLookup || active != null) {
        val stop = stopLookup || active == true
        val kind = when {
            stopLookup -> ProtocolOperationKind.QBITTORRENT_METADATA_STOP
            stop -> ProtocolOperationKind.QBITTORRENT_STOP
            else -> ProtocolOperationKind.QBITTORRENT_START
        }
        OnDetailsDashboard {
            Text(tr("q_bittorrent_run_control.on_requires_qbittorrent_5_1_0_5",
                "{kindLabel} on {profileLabel} requires qBittorrent 5.1.0, 5.1.2, 5.1.4 or 5.3.1. {stop, select, yes {With its queue " +
                "on, a waiting transfer may take the free place.} other {If its queue is full, you choose what happens before " +
                "anything changes.}}",
                kind.label, profile.label, stop))
            if (stopLookup) Text(tr("q_bittorrent_run_control.only_an_active_metadata_lookup_with_no",
                "Only an active metadata lookup with no payload is eligible. If metadata arrives during Stop, the same job may be " +
                "paused. Check it in qBittorrent before resuming."))
            else if (startLookup) Text(tr("q_bittorrent_run_control.qbittorrent_fetches_the_file_list_then_downloads",
                "qBittorrent fetches the file list, then downloads every file at once. To choose files first, add the magnet again " +
                "with metadata fetched before the download."))
            else if (stop) Text(tr("q_bittorrent_run_control.chunks_reads_the_private_definition_to_verify",
                "Chunks reads the private definition to verify this job. Files are kept."))
            else Text(tr("q_bittorrent_run_control.chunks_reads_two_private_definitions_and_checks",
                "Chunks reads two private definitions and checks that every file is wanted. Start can allocate files, download and " +
                "share data on this client."))
        }
        val operations = remember(profile.identityWitness, registration) { create() }
        val admission = remember(operations) {
            (operations.client as? QBittorrentClient)?.takeIf { it.ownsProfile(profile.id) }
                ?.let { RemoteCapacityDialog(it, profile.id, profile.identityWitness, owner) }
        }
        admission?.Host(profile.label, latest())
        suspend fun run(client: QBittorrentClient, document: QBittorrentClient.RunDocument? = null): ClientOperationOutcome =
            if (stop || startLookup || admission == null || operations.session().version !in QBittorrentClient.admissionVersions)
                client.setReportedStarted(registration, start = !stop, metadataOnly = stopLookup || startLookup, document = document)
            else admission.start(registration.locator, operations, registration.receiptHash,
                ready = { client.readyToStart(registration, document) }) {
                client.setReportedStarted(registration, start = true, document = document)
            }
        fun dispatch(kind: ProtocolOperationKind, action: suspend () -> ClientOperationOutcome) {
            if (!latest() || busy) return
            val credentials = RemoteCredentialLock.capture()
            val policy = TransferPrivacyPolicyStore.revision
            val lifecycle = TransferPrivacyRuntime.lifecycleRevision
            fun current() = latest() && RemoteCredentialLock.current(credentials) &&
                policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
            val ticket = owner.begin(key, profile.identityWitness, kind)
                ?: return
            busy = true
            message = ""
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val result = withContext(owner.writeContext(ticket, ::current, tr("common.review_expired", "Review expired"))) { action() }
                    owner.complete(ticket, result)
                    if (current()) {
                        message = admission?.confirmed?.takeIf { result is ClientOperationOutcome.Verified && kind == ProtocolOperationKind.QBITTORRENT_START }
                            ?: ProtocolOperationText.describe(kind.label, result, profile.label)
                        refresh()
                    }
                } finally {
                    owner.cancel(ticket)
                    busy = false
                }
            }
        }
        val enabled = !busy && !owner.blocksWrite(key)
        val runLabel = if (stopLookup) tr("q_bittorrent_run_control.check_and_stop_metadata_lookup", "Check and stop metadata lookup") else if (startLookup) tr("q_bittorrent_run_control.fetch_metadata_and_start",
            "Fetch metadata and start")
            else tr("q_bittorrent_run_control.verify_and", "Verify and {kindLabel}", kind.label.lowercase())
        val inDetails = startsOpen()
        val runNow: () -> Unit = {
            (operations.client as? QBittorrentClient)?.takeIf { it.ownsProfile(profile.id) }
                ?.let { client -> dispatch(kind) { run(client) } }
        }
        DashboardAction(DetailsAction.START_STOP, touch) { cell ->
            if (inDetails) ActionTile(if (stop) tr("common.stop", "Stop") else tr("common.start", "Start"), if (stop) ChunksColors.Purple else ChunksColors.Green,
                onClick = runNow, enabled = enabled, modifier = cell.semantics { contentDescription = runLabel },
                icon = if (stop) R.drawable.chunks_glyph_stop else R.drawable.chunks_glyph_play, compact = true,
                identity = tr("common.start_stop", "Start/Stop"))
            else OutlinedButton(enabled = enabled, modifier = cell, onClick = runNow) { Text(runLabel) }
        }
        if (stopLookup || startLookup) return
        if (!stop) InSection(DetailsSection.FILES) { ExistingDataCheck(profile, registration, enabled, { latest() }) {
            val client = create().client as? QBittorrentClient
            if (client?.ownsProfile(profile.id) == true)
                dispatch(ProtocolOperationKind.QBITTORRENT_RECOVERY) { client.checkExistingData(registration) }
        } }
        val matched = if (documentPicker != null) RunWithDocument(documentPicker, registration, stop, enabled, { latest() }) { document ->
            val client = operations.client as? QBittorrentClient
            if (client?.ownsProfile(profile.id) == true) dispatch(kind) { run(client, document) }
        } else null
        val selection = matched
        val document = selection?.document
        val latestDocument by rememberUpdatedState(document)
        fun reviewCurrent() = latest() && latestDocument === document && selection?.current?.invoke() != false
        InSection(DetailsSection.SPEED) {
            for (direction in QBittorrentClient.CapDirection.entries) {
                ReportedCapControl(profile, registration, direction, enabled, document, ::reviewCurrent) { change ->
                    val operation = when (direction) {
                        QBittorrentClient.CapDirection.UPLOAD -> ProtocolOperationKind.QBITTORRENT_CAP
                        QBittorrentClient.CapDirection.DOWNLOAD -> ProtocolOperationKind.QBITTORRENT_DOWNLOAD_CAP
                    }
                    dispatch(operation, change)
                }
            }
        }
        if (!stop) InSection(DetailsSection.FILES) {
            ReportedPriorityControl(profile, registration, enabled, document, ::reviewCurrent, ::dispatch)
        }
        ReportedTransferDetails(profile, registration, copyOwner, { latest() }, ::dispatch, writable = enabled, fileCheck = fileCheck)
        val queue = (operations.client as? QBittorrentClient)
            ?.takeIf { it.ownsProfile(profile.id) } ?: return
        InSection(DetailsSection.PRIORITY) {
            Text(tr("q_bittorrent_run_control.queue_order_needs_qbittorrent_4_6_3",
                "Queue order needs qBittorrent 4.6.3, 5.1.0, 5.1.4 or 5.3.1 with queueing on. It does not start or stop this job."))
            ReviewedQueueOrderActions(queue, registration.locator, registration.queueOwner.token, enabled, { latest() },
                local = registration.queueOwner) { reviewed, target ->
                if (target is io.github.gamesbyian.chunks.rpc.QueueOrderMove) dispatch(ProtocolOperationKind.QBITTORRENT_QUEUE_ORDER) {
                    queue.moveReportedInQueue(registration, reviewed, target)
                }
            }
        }
    }
}

@Composable
private fun ExistingDataCheck(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity,
    enabled: Boolean, ownerCurrent: () -> Boolean, submit: () -> Unit
) {
    val guard = rememberGuardedSettingApply(profile to registration) { enabled && ownerCurrent() }
    var review by remember(guard, enabled) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    val shown = review?.takeIf { it.current() }
    val touch = Modifier.heightIn(min = 48.dp)
    if (shown == null) {
        OutlinedButton(enabled = enabled, modifier = touch, onClick = { review = guard.capture() }) {
            Text(tr("q_bittorrent_run_control.review_existing_data", "Review existing data"))
        }
        return
    }
    Text(tr("q_bittorrent_run_control.check_files_already_in_on_use_only",
        "Check files already in {place} on {profileLabel}. Use only for a stopped transfer with all files wanted and no reported " +
        "pieces or downloads. Chunks reads the private definition.",
        registration.place, profile.label))
    Text(tr("q_bittorrent_run_control.qbittorrent_starts_the_job_temporarily_to_recheck",
        "qBittorrent starts the job temporarily to recheck it. It can contact peers and trackers. Check your files first. Turn off " +
        "queueing, automatic management, share limits, completion scripts, backups and email, preallocation, incomplete folders and " +
        "the incomplete suffix."))
    Text(tr("q_bittorrent_run_control.confirmation_means_qbittorrent_now_reports_every_piece",
        "Confirmation means qBittorrent now reports every piece present and the transfer stopped. If the result is unclear, check the " +
        "client before taking further action."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = enabled, modifier = place, onClick = {
            if (review === shown && shown.current()) {
                review = null
                submit()
            }
        }) { Text(tr("q_bittorrent_run_control.recheck_existing_data", "Recheck existing data")) }
        OutlinedButton(modifier = place, onClick = { review = null }) { Text(tr("q_bittorrent_run_control.cancel_recheck", "Cancel recheck")) }
    }
}

@Composable
private fun ReportedPriorityControl(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity,
    enabled: Boolean, document: QBittorrentClient.RunDocument?, ownerCurrent: () -> Boolean,
    submit: (ProtocolOperationKind, suspend () -> ClientOperationOutcome) -> Unit
) {
    val scope = rememberCoroutineScope()
    val latest = remember(document, profile, registration) { ownerCurrent }
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credentials = RemoteCredentialLock.capture()
    var review by remember(profile, registration, document, enabled, policy, lifecycle, credentials) { mutableStateOf<QBittorrentClient.PriorityReview?>(null) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    val shown = review
    if (shown == null) {
        val source = if (document == null) tr("q_bittorrent_run_control.the_private_export", "the private export") else tr("q_bittorrent_run_control.the_matching_document",
            "the matching document")
        Text(tr("q_bittorrent_run_control.review_file_priorities_on_chunks_checks_the",
            "Review file priorities on {profileLabel}. Chunks checks the file list twice against {source}. Priority edits keep the " +
            "job stopped. To start with some files skipped, review the selection here.",
            profile.label, source))
        OutlinedButton(enabled = enabled && !reading, modifier = touch, onClick = {
            if (!latest() || reading) return@OutlinedButton
            val client = profile.operations?.invoke()?.client as? QBittorrentClient ?: return@OutlinedButton
            if (!client.ownsProfile(profile.id)) return@OutlinedButton
            fun current() = latest() && RemoteCredentialLock.current(credentials) &&
                policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
            reading = true
            failed = false
            scope.launch {
                try {
                    val loaded = withContext(RemoteWriteOwnerFence(::current)) { client.reviewReportedPriorities(registration, document) }
                    if (current()) {
                        review = loaded
                        failed = loaded == null
                    }
                } finally { reading = false }
            }
        }) { Text(if (reading) tr("common.checking_files", "Checking files…") else tr("q_bittorrent_run_control.review_file_priorities", "Review file priorities")) }
        if (failed) Text(tr("q_bittorrent_run_control.could_not_verify_the_stopped_file_list",
            "Could not verify the stopped file list. Check the job in qBittorrent."))
        return
    }
    fun valid() = enabled && review === shown && latest() && RemoteCredentialLock.current(credentials) &&
        policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    ReportedFileChoices(shown, enabled) { files, target ->
        val valid = valid()
        review = null
        if (valid) submit(ProtocolOperationKind.QBITTORRENT_PRIORITY) { shown.set(files, target) }
    }
    val start = shown.startSelected
    if (start != null) SelectedFileStart(shown, profile.label, registration.place, enabled) {
        if (valid()) {
            review = null
            submit(ProtocolOperationKind.QBITTORRENT_START, start)
        }
    }
    OutlinedButton(modifier = touch, onClick = { review = null }) { Text(tr("q_bittorrent_run_control.close_file_review",
        "Close file review")) }
}

private const val FILES_SHOWN = 50

/** Every file of a v2 or hybrid job with its level. The person ticks any number of them and gives them one level. */
@Composable
internal fun ReportedFileChoices(review: QBittorrentClient.PriorityReview, enabled: Boolean, change: (Set<Int>, WantedPriority) -> Unit) {
    val touch = Modifier.heightIn(min = 48.dp)
    var ticked by remember(review) { mutableStateOf(emptySet<Int>()) }
    var shown by remember(review) { mutableIntStateOf(FILES_SHOWN) }
    val all = review.files.mapTo(LinkedHashSet()) { it.index }
    Text(tr("q_bittorrent_run_control.files_to_download",
        "{allCount} files · {allCount2} to download",
        all.size, all.count { review.priority(it) != WantedPriority.SKIP }))
    if (review.canSelect) Text(tr("q_bittorrent_run_control.keep_at_least_one_file_selected_skip",
        "Keep at least one file selected. Skip changes the file priority. On Start, qBittorrent can still allocate space for skipped " +
        "files."))
    else if (review.startSelected != null) Text(tr("q_bittorrent_run_control.resume_keeps_these_file_choices_you_can",
        "Resume keeps these file choices. You can still change the priority of wanted files."))
    else if (all.size > 1) Text(tr("q_bittorrent_run_control.changing_which_files_download_requires_a_stopped",
        "Changing which files download requires a stopped job before the first download. Preallocation, the incomplete suffix and " +
        "separate incomplete and unwanted folders must be off. If the selection cannot be verified, check it in qBittorrent."))
    review.files.take(shown).forEach { file ->
        Row(touch.fillMaxWidth().toggleable(file.index in ticked, enabled = enabled, role = Role.Checkbox) { on ->
            ticked = if (on) ticked + file.index else ticked - file.index
        }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("QBittorrentRunControl.1", file.index in ticked, onCheckedChange = null, enabled = enabled)
            Text("${file.path} · ${review.priority(file.index).label} · ${Units.bytes(file.sizeBytes)}", Modifier.padding(start = 8.dp))
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (shown < review.files.size) OutlinedButton(modifier = place, onClick = { shown += FILES_SHOWN }) {
            Text(tr("q_bittorrent_run_control.show_more_files_left", "Show more files ({filesCount} left)", review.files.size - shown)) }
        if (all.size > 1) OutlinedButton(enabled = enabled, modifier = place, onClick = { ticked = if (ticked == all) emptySet() else all }) {
            Text(if (ticked == all) tr("q_bittorrent_run_control.clear_the_ticks", "Clear the ticks") else tr("q_bittorrent_run_control.tick_all_files",
                "Tick all {allCount} files",
                all.size)) }
    }
    val many = if (ticked.size == 1) tr("common.this_file", "this file") else tr("q_bittorrent_run_control.these_files", "these {tickedCount} files", ticked.size)
    if (ticked.isNotEmpty()) for (target in WantedPriority.entries) {
        if (review.allows(ticked, target)) OutlinedButton(enabled = enabled, modifier = touch, onClick = { change(ticked, target) }) {
            Text(if (target == WantedPriority.SKIP) tr("q_bittorrent_run_control.skip", "Skip {many}", many) else tr("q_bittorrent_run_control.set_to",
                "Set {many} to {targetLabel}",
                many, target.label))
        }
    }
}

@Composable
internal fun SelectedFileStart(
    review: QBittorrentClient.PriorityReview, label: String, place: String, enabled: Boolean, confirm: () -> Unit
) {
    val action = if (review.completedBytes != null) tr("common.resume", "Resume") else tr("common.start", "Start")
    var expanded by remember(review) { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    if (!expanded) {
        OutlinedButton(enabled = enabled, modifier = touch, onClick = { expanded = true }) {
            Text(tr("q_bittorrent_run_control.review_selected_files_before", "Review selected files before {action}", action))
        }
        return
    }
    Text(tr("q_bittorrent_run_control.on", "{action} on {label} · {place}", action, label, place))
    review.completedBytes?.let { Text(tr("q_bittorrent_run_control.qbittorrent_reports_bytes_completed_check_the_existing",
        "qBittorrent reports {value} bytes completed. Check the existing files on that client first.",
        it)) }
    if (review.completedBytes == review.files.filter { review.priority(it.index) != WantedPriority.SKIP }.sumOf { it.sizeBytes })
        Text(tr("q_bittorrent_run_control.all_selected_files_are_reported_complete_resume",
            "All selected files are reported complete. Resume can seed them or download missing data."))
    for (file in review.files) {
        val choice = if (review.priority(file.index) == WantedPriority.SKIP) tr("common.skip", "Skip") else tr("common.download", "Download")
        Text(tr("q_bittorrent_run_control.bytes", "{choice} · {path} · {sizeBytes} bytes", choice, file.path, file.sizeBytes))
    }
    Text(tr("q_bittorrent_run_control.can_download_and_share_data_skipped_files",
        "{action} can download and share data. Skipped files can still appear on disk at full size. Check the destination first. " +
        "Queueing must be off.",
        action))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = enabled, modifier = place, onClick = {
            if (expanded) {
                expanded = false
                confirm()
            }
        }) { Text(tr("q_bittorrent_run_control.with_this_selection", "{action} with this selection", action)) }
        OutlinedButton(modifier = place, onClick = { expanded = false }) { Text(tr("q_bittorrent_run_control.cancel_selection_review",
            "Cancel selection review")) }
    }
}

@Composable
private fun ReportedCapControl(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity,
    direction: QBittorrentClient.CapDirection, enabled: Boolean, document: QBittorrentClient.RunDocument?, ownerCurrent: () -> Boolean,
    submit: (suspend () -> ClientOperationOutcome) -> Unit
) {
    key(profile, registration, document) {
        val source = if (document == null) tr("q_bittorrent_run_control.the_private_export", "the private export") else tr("q_bittorrent_run_control.the_matching_document_and_file_list",
            "the matching document and file list")
        TransferCapControl(profile.label, direction, enabled, source, ownerCurrent, load = {
            val client = profile.operations?.invoke()?.client as? QBittorrentClient
            client?.takeIf { it.ownsProfile(profile.id) }?.reviewReportedCap(registration, direction, document)
        }, submit = submit)
    }
}

@Composable
internal fun V1CapControls(client: QBittorrentClient, hash: String, clientLabel: String, profileId: String,
    generation: String, ownerCurrent: () -> Boolean,
    submit: (String, ProtocolOperationKind, suspend () -> ClientOperationOutcome) -> Unit
) {
    if (!client.ownsProfile(profileId)) return
    key(client, hash, profileId, generation) {
        QBitSequenceControl({ client.reviewV1Sequence(hash, it) }, ownerCurrent, submit, firstLast = false)
        QBitSequenceControl({ client.reviewV1Sequence(hash, it) }, ownerCurrent, submit, firstLast = true)
        for (direction in QBittorrentClient.CapDirection.entries) {
            TransferCapControl(clientLabel, direction, true, tr("q_bittorrent_run_control.the_full_v1_hash_and_current_registration",
                "the full v1 hash and current registration"),
                ownerCurrent, load = { client.reviewV1Cap(hash, direction) }) { change ->
                submit(tr("q_bittorrent_run_control.transfer_limit", "Transfer {directionLabel} limit", direction.label), ProtocolOperationKind.TRANSFER_LIMIT, change)
            }
        }
    }
}

@Composable
private fun TransferCapControl(clientLabel: String, direction: QBittorrentClient.CapDirection,
    enabled: Boolean, source: String, ownerCurrent: () -> Boolean,
    load: suspend () -> QBittorrentClient.CapReview?, submit: (suspend () -> ClientOperationOutcome) -> Unit
) {
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(ownerCurrent)
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credentials = RemoteCredentialLock.capture()
    var review by remember(direction, enabled, policy, TransferPrivacyRuntime.visibilityRevision, credentials) {
        mutableStateOf<QBittorrentClient.CapReview?>(null)
    }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    fun current() = latest() && RemoteCredentialLock.current(credentials) &&
        policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    val shown = review
    if (shown == null) {
        Text(tr("q_bittorrent_run_control.review_this_transfers_limit_on_chunks_uses",
            "Review this transfer’s {directionLabel} limit on {clientLabel}. Chunks uses {source} to verify the transfer before " +
            "checking the limit.",
            direction.label, clientLabel, source))
        OutlinedButton(enabled = enabled && !reading, modifier = touch, onClick = {
            if (!current() || reading) return@OutlinedButton
            reading = true
            failed = false
            scope.launch {
                try {
                    val loaded = withContext(RemoteWriteOwnerFence(::current)) { load() }
                    if (current()) {
                        review = loaded
                        failed = loaded == null
                    }
                } finally { reading = false }
            }
        }) { Text(if (reading) tr("q_bittorrent_run_control.checking_limit", "Checking {directionLabel} limit…", direction.label) else tr("q_bittorrent_run_control.review_limit",
            "Review {directionLabel} limit",
            direction.label)) }
        if (failed) Text(tr("q_bittorrent_run_control.could_not_verify_this_limit_check_the",
            "Could not verify this {directionLabel} limit. Check the transfer in qBittorrent.",
            direction.label))
        return
    }
    ReportedCapForm(clientLabel, direction, shown, enabled,
        current = { current() && review === shown }, close = { review = null }) { target ->
        if (review === shown && current()) {
            review = null
            submit { shown.apply(target) }
        }
    }
}

@Composable
internal fun ReportedCapForm(
    clientLabel: String, direction: QBittorrentClient.CapDirection, shown: QBittorrentClient.CapReview,
    enabled: Boolean, current: () -> Boolean, close: () -> Unit, submit: (Long) -> Unit
) {
    val touch = Modifier.heightIn(min = 48.dp)
    fun apply(target: Long) {
        if (enabled && current()) submit(target)
    }
    var input by remember(shown) { mutableStateOf("") }
    val limit = input.toLongOrNull()?.takeIf { it in 1..2_097_151L }?.times(1024L)
    val value = if (shown.current == 0L) tr("common.unlimited", "Unlimited") else tr("q_bittorrent_run_control.b_s", "{current} B/s", shown.current)
    Text(tr("q_bittorrent_run_control.current_limit_this_affects_only_this_transfer",
        "Current {directionLabel} limit · {value}. This affects only this transfer on {clientLabel}. Chunks checks its registration " +
        "before and after applying the change.",
        direction.label, value, clientLabel))
    if (direction == QBittorrentClient.CapDirection.UPLOAD)
        Text(tr("q_bittorrent_run_control.an_active_smart_seeding_rule_may_reapply",
            "An active Smart Seeding rule may reapply its upload limit."))
    var draft by remember(shown) { mutableStateOf<NativeSettingsDraft?>(null) }
    val saved = draft
    if (saved != null) {
        val proposed = if (saved.value == 0L) tr("common.unlimited", "Unlimited") else tr("q_bittorrent_run_control.b_s_2", "{savedValue} B/s", saved.value)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = enabled, modifier = place, onClick = {
                if (draft === saved && saved.key == direction.label) apply(saved.value)
            }) { Text(tr("q_bittorrent_run_control.apply_saved_limit",
                "Apply saved {directionLabel} limit · {proposed}",
                direction.label, proposed)) }
            OutlinedButton(modifier = place, onClick = { draft = null }) { Text(tr("q_bittorrent_run_control.cancel_saved_limit",
                "Cancel saved limit")) }
        }
        return
    }
    if (shown.current in 0L..Int.MAX_VALUE.toLong()) {
        PortableNativeSettingsControls(PortableNativeSettings.Client.QBITTORRENT_TRANSFER, shown,
            mapOf(direction.label to shown.current), tr("q_bittorrent_run_control.copy_or_compare_this_limit",
                "Copy or compare this {directionLabel} limit",
                direction.label),
            reviewable = { field, target -> field == direction.label && target != shown.current },
            onReview = { draft = it }) { enabled && current() }
    }
    OutlinedTextField(input, { if (it.length <= 7 && it.all { c -> c in '0'..'9' }) input = it },
        label = { Text(tr("q_bittorrent_run_control.new_limit_1_2097151_kib_s",
            "New {directionLabel} limit (1–2097151 KiB/s)",
            direction.label)) }, singleLine = true)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = enabled && limit != null && limit != shown.current, modifier = place,
            onClick = { if (limit != null) apply(limit) }) {
            Text(if (limit == null) tr("q_bittorrent_run_control.apply_limit", "Apply {directionLabel} limit", direction.label) else tr("q_bittorrent_run_control.set_limit_to_kib_s",
                "Set {directionLabel} limit to {input} KiB/s",
                direction.label, input))
        }
        if (shown.current > 0L) OutlinedButton(enabled = enabled, modifier = place, onClick = { apply(0L) }) {
            Text(tr("q_bittorrent_run_control.remove_this_transfers_limit",
                "Remove this transfer’s {directionLabel} limit",
                direction.label))
        }
        OutlinedButton(modifier = place, onClick = close) { Text(tr("q_bittorrent_run_control.close_limit_review",
            "Close {directionLabel} limit review",
            direction.label)) }
    }
}

/** An independent definition can attest the layout when the WebUI cannot export piece layers. */
internal class MatchedRunDocument(val document: QBittorrentClient.RunDocument, val current: () -> Boolean)

@Composable
internal fun RunWithDocument(
    picker: QBittorrentDocumentPicker,
    registration: QBittorrentReportedIdentity, stop: Boolean, enabled: Boolean,
    ownerCurrent: () -> Boolean, submit: (QBittorrentClient.RunDocument) -> Unit
): MatchedRunDocument? {
    val resolver = androidx.compose.ui.platform.LocalContext.current.contentResolver
    val latest by rememberUpdatedState(ownerCurrent)
    val available by rememberUpdatedState(enabled)
    val guard = rememberGuardedSettingApply(registration to stop) { latest() && available }
    var reading by remember(guard) { mutableStateOf(false) }
    var error by remember(guard) { mutableStateOf(false) }
    var review by remember(guard) { mutableStateOf<Pair<GuardedSettingApply.Witness, QBittorrentClient.RunDocument>?>(null) }
    val selected = picker.selected
    LaunchedEffect(selected, guard, enabled) {
        if (selected == null || !enabled) return@LaunchedEffect
        val (request, uri) = selected
        if (request.registration != registration || request.stop != stop || !request.current()) {
            picker.clear()
            return@LaunchedEffect
        }
        val witness = guard.capture()
        if (!witness.current()) return@LaunchedEffect
        reading = true
        try {
            val bytes = SharedTorrentDocument.readPickedCandidate(resolver, uri) { witness.current() }
            val document = withContext(kotlinx.coroutines.Dispatchers.Default) {
                QBittorrentClient.RunDocument.check(registration, bytes)
            }
            if (witness.current() && picker.selected === selected) review = witness to document
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (witness.current()) error = true
        } finally {
            reading = false
        }
        if (picker.selected === selected) picker.clear()
    }
    val touch = Modifier.heightIn(min = 48.dp)
    val chosen = review?.takeIf { it.first.current() }
    InSection(DetailsSection.FILES) {
        if (chosen == null) {
            Text(tr("q_bittorrent_run_control.if_qbittorrent_cannot_export_metadata_choose_a",
                "If qBittorrent cannot export metadata, choose a matching .torrent to check on this device. Chunks keeps the original " +
                "and never uploads it."))
            OutlinedButton(enabled = enabled && !picker.busy && picker.selected == null && !reading, modifier = touch, onClick = {
                if (!picker.busy && picker.selected == null && !reading && guard.capture().current()) {
                    error = false
                    try {
                        picker.choose(registration, stop)
                    } catch (_: android.content.ActivityNotFoundException) {
                        error = true
                    }
                }
            }) { Text(if (reading) tr("q_bittorrent_run_control.checking_document", "Checking document…") else tr("q_bittorrent_run_control.choose_matching_torrent",
                "Choose matching .torrent")) }
            if (error) Text(tr("q_bittorrent_run_control.could_not_verify_a_complete_supported_document",
                "Could not verify a complete supported document against all reported hashes."))
        } else {
            val definition = chosen.second.definition
            Text(tr("q_bittorrent_run_control.hashes_match_files_chunks_will_check_all",
                "Hashes match {definitionName} · {filesCount} files. Chunks will check all remote paths, sizes and file choices " +
                "twice. {detail}",
                definition.name, definition.files.size, if (stop) tr("q_bittorrent_run_control.stop_keeps_the_files", "Stop keeps the files.") else tr("q_bittorrent_run_control.start_uses_the_clients_trackers_and_can",
                    "Start uses the client's trackers and can download and share all files in {place}.",
                    registration.place)))
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(enabled = enabled, modifier = place, onClick = {
                    if (review === chosen && chosen.first.current()) {
                        review = null
                        submit(chosen.second)
                    }
                }) { Text(if (stop) tr("q_bittorrent_run_control.verify_and_stop_with_document", "Verify and stop with document") else tr("q_bittorrent_run_control.verify_and_start_with_document",
                    "Verify and start with document")) }
                OutlinedButton(modifier = place, onClick = { if (review === chosen) review = null }) { Text(tr("common.cancel", "Cancel")) }
            }
        }
    }
    return chosen?.let { match -> MatchedRunDocument(match.second) { review === match && match.first.current() } }
}

@Composable
internal fun QBitSequenceControl(load: suspend (Boolean) -> QBittorrentClient.SequenceReview?, ownerCurrent: () -> Boolean,
    submit: (String, ProtocolOperationKind, suspend () -> ClientOperationOutcome) -> Unit, firstLast: Boolean
) {
    val preference = if (firstLast) tr("q_bittorrent_run_control.first_and_last_piece_priority", "first and last piece priority") else tr("common.sequential_download", "sequential download")
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(ownerCurrent)
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credentials = RemoteCredentialLock.capture()
    fun current() = latest() && RemoteCredentialLock.current(credentials) &&
        policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    var review by remember(policy, lifecycle, credentials) { mutableStateOf<QBittorrentClient.SequenceReview?>(null) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val shown = review
    if (shown == null) {
        OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (!current() || reading) return@OutlinedButton
            reading = true
            failed = false
            scope.launch {
                try {
                    val result = withContext(RemoteWriteOwnerFence(::current)) { load(firstLast) }
                    if (current()) {
                        review = result
                        failed = result == null
                    }
                } finally { reading = false }
            }
        }) { Text(if (reading) tr("q_bittorrent_run_control.checking", "Checking {preference}…", preference) else tr("q_bittorrent_run_control.review", "Review {preference}", preference)) }
        if (failed) Text(tr("q_bittorrent_run_control.check_the_stopped_incomplete_transfer_in_qbittorrent",
            "Check the stopped, incomplete transfer in qBittorrent. Force Start and {firstLast, select, yes {sequential download} " +
            "other {first and last piece priority}} must be off.",
            firstLast))
    } else {
        SequentialPreferenceForm(PortableNativeSettings.Client.QBITTORRENT_TRANSFER, shown, shown.on,
            { current() && review === shown }, firstLast) { desired ->
            if (current() && review === shown && shown.on != desired) {
                review = null
                submit(tr("q_bittorrent_run_control.turn_on",
                    "Turn {preference} {desired, select, yes {on} other {off}}",
                    preference, desired),
                    if (firstLast) ProtocolOperationKind.FIRST_LAST_PRIORITY else ProtocolOperationKind.TRANSFER_SEQUENTIAL, shown.toggle)
            }
        }
        OutlinedButton(onClick = { review = null }) { Text(tr("q_bittorrent_run_control.close", "Close {preference}", preference)) }
    }
}

@Composable
internal fun SequentialPreferenceForm(format: PortableNativeSettings.Client, owner: Any, on: Boolean,
    current: () -> Boolean, firstLast: Boolean = false, apply: (Boolean) -> Unit
) {
    var reviewing by remember(owner, on) { mutableStateOf(false) }
    val field = if (firstLast) "first-last" else "sequential"
    val preference = if (firstLast) tr("q_bittorrent_run_control.first_and_last_piece_priority", "first and last piece priority") else tr("common.sequential_download", "sequential download")
    val action = if (on) tr("q_bittorrent_run_control.turn_off", "Turn off {preference}", preference) else tr("q_bittorrent_run_control.turn_on_2", "Turn on {preference}", preference)
    Text(tr("q_bittorrent_run_control.on_2",
        "{preference} · {on, select, yes {On} other {Off}}",
        preference.replaceFirstChar { it.uppercase() }, on))
    if (reviewing) {
        Text(if (on) tr("q_bittorrent_run_control.resume_normal_piece_selection_at_the_next",
            "Resume normal piece selection at the next Start. This transfer stays stopped.")
            else if (firstLast) tr("q_bittorrent_run_control.give_the_first_and_last_pieces_higher",
                "Give the first and last pieces higher priority at the next Start. Other pieces can still arrive first. The transfer " +
                "stays stopped.")
            else tr("q_bittorrent_run_control.prefer_earlier_pieces_at_the_next_start",
                "Prefer earlier pieces at the next Start. This transfer stays stopped. File priorities stay the same."))
        if (format == PortableNativeSettings.Client.QBITTORRENT_TRANSFER)
            Text(tr("q_bittorrent_run_control.qbittorrent_toggles_this_setting_avoid_changing_it",
                "qBittorrent toggles this setting. Avoid changing it in another client during this review."))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { if (reviewing && current()) { reviewing = false; apply(!on) } }, modifier = place) { Text(action) }
            OutlinedButton(onClick = { reviewing = false }, modifier = place) { Text(tr("common.cancel", "Cancel")) }
        }
    } else {
        OutlinedButton(onClick = { if (current()) reviewing = true }) { Text(action + "…") }
        val value = if (on) 1L else 0L
        PortableNativeSettingsControls(format, owner, mapOf(field to value), tr("q_bittorrent_run_control.copy_or_compare",
            "Copy or compare {preference}",
            preference),
            reviewable = { key, target -> key == field && target == 1L - value },
            onReview = { if (current()) reviewing = true }, current = current)
    }
}
