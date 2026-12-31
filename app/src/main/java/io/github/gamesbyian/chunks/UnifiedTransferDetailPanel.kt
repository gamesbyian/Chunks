package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gamesbyian.chunks.model.EnvironmentOperation
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.RemoteStallEvidence
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Shared detail surface, independent of engine navigation and command executors.
 * The caller must resolve the exact key in its owning environment. The optional
 * controls belong to the screen that owns the exact account; this panel never
 * switches accounts or dispatches a mutation itself.
 *
 * It opens as a compact dashboard. Everything else stands in the focused views of
 * [DetailsSection]. Vertical scroll and 48dp-class controls keep all evidence reachable
 * on 320dp widths and with large text or keyboard/screen-reader navigation.
 */
@Composable
internal fun UnifiedTransferDetailPanel(
    detail: UnifiedTransferDetail,
    environmentLabel: String,
    onBack: () -> Unit,
    /** Exact client identity (address/instance) for technical disclosure; the header stays short. */
    exactEnvironmentLabel: String? = null,
    copyOwner: DetailCopyOwner? = null,
    /** The signed-in connection of this transfer's own remote client, for read-only facts. */
    connection: ProtocolMoveTarget? = null,
    onOpenOwningList: (() -> Unit)? = null,
    /** The screen's own Start or Stop for this exact transfer, and what it last reported. */
    startStop: (@Composable (UnifiedTransferObservation, Modifier) -> Unit)? = null,
    startStopResult: List<String> = emptyList(),
    onRefreshOwningList: (() -> Unit)? = null,
    /** Only an authenticated, matching environment adapter may offer this read-only probe. */
    onCheckCapabilities: (() -> Unit)? = null,
    capabilityCheckInProgress: Boolean = false,
    capabilityCheckError: String? = null,
    onInspectStall: (() -> Unit)? = null,
    stallCheckInProgress: Boolean = false,
    stallReport: RemoteStallEvidence? = null,
    stallCheckError: String? = null,
    /** Exact owning environment's existing palette choice; its name remains the identity. */
    environmentHue: EnvironmentHue? = null,
    /** Optional Similar Transfers over authorized inventory; null hides the section. */
    similar: (@Composable (UnifiedTransferObservation) -> Unit)? = null,
    /** The authenticated owning adapter supplies operations without another list route. */
    exactServerOperations: (@Composable () -> Unit)? = null,
    /** Local-device-only operations for this exact job (e.g. foreign partial recovery). */
    localOperations: (@Composable () -> Unit)? = null,
    /** Display-name (Chunks alias) editor for an authorized owner; never renames payload. */
    naming: (@Composable (UnifiedTransferObservation) -> TransferNaming)? = null,
    collections: (@Composable (UnifiedTransferObservation) -> Unit)? = null,
    /** The screen's own Remove for this exact transfer. [removing] while it asks what to remove. */
    removal: (@Composable (UnifiedTransferObservation, Modifier) -> Unit)? = null,
    removing: Boolean = false,
    /** Exact owner for device-local Details preferences, authorized by the caller. */
    privateOwnerScope: String? = null
) = androidx.compose.runtime.key(detail.key) {
    // Binding a pending Local row starts a new review, including every remembered dialog.
    val hidden = detail.readState == TransferDetailReadState.LOCKED
    // Presentation state only. Never retain a mutation authority or stale command review.
    val opened = rememberSaveable(detail.key.environment.value, detail.key.storedIdentity()) {
        mutableStateOf(DetailsShortcut.pending?.takeIf { it.key == detail.key }?.section?.takeIf { !it.inline }?.name) }
    val unfolded = rememberSaveable(detail.key.environment.value, detail.key.storedIdentity()) { mutableStateOf("") }
    val nav = remember(opened, unfolded) { DetailsNav(opened, unfolded) }
    val seedDisclosures = if (detail.key.environment == EnvironmentSnapshots.LOCAL) {
        key(detail.observation?.localRegistration, detail.observation?.reportedSaveFolder, hidden) {
            rememberSaveable(saver = LocalSeedDisclosures.Saver) { LocalSeedDisclosures() }
        }
    } else null
    val section = nav.open.takeUnless { hidden }
    // A view opened from the card goes back to the list. One opened from the dashboard goes back to the dashboard.
    val leave = detailsShortcutBack(detail.key, nav, onBack)
    PartBackHandler(section != null, leave)
    val move = TransferRowReviewRequest.pending?.takeIf { it.key == detail.key && it.review == TransferRowReview.MOVE }
    LaunchedEffect(move) { if (move != null) nav.show(DetailsSection.COPY) }
    val dashboardScroll = rememberScrollState()
    val sectionScrolls = remember { mutableMapOf<DetailsSection, ScrollState>() }
    val current = detail.readState == TransferDetailReadState.CURRENT
    CompositionLocalProvider(LocalDetailsNav provides nav, LocalSeedDisclosureState provides seedDisclosures) {
        DetailsColumn(
            // The global root keeps its Transfers pane title, but entering
            // dedicated Details is a distinct screen-reader window. Never put
            // a file name, passkey or remote account in this route announcement.
            modifier = Modifier.fillMaxSize()
                .verticalScroll(section?.let { sectionScrolls.getOrPut(it) { ScrollState(0) } } ?: dashboardScroll).padding(16.dp)
                .testTag(ChunksSemantics.DETAILS_SCREEN)
                .semantics { paneTitle = section?.let { tr("unified_transfer_detail_panel.transfer_details",
                    "{label}, transfer details",
                    it.label) } ?: tr("unified_transfer_detail_panel.transfer_details_2",
                    "Transfer details") },
            spacing = 12.dp
        ) {
            if (section != null) DetailsSectionHeader(section, detail.observation?.displayName, leave)
            TransferRowReviewNotice(detail.key)
            val transfer = detail.observation.takeUnless { hidden }
            if (transfer != null) OnDetailsDashboard(12.dp) {
                TransferDetailHeader(detail, transfer, environmentLabel, environmentHue, copyOwner, naming?.invoke(transfer))
                if (startStop != null) DashboardAction(DetailsAction.START_STOP, Modifier) { startStop(transfer, it) }
                DetailsActionRow(nav, removing, removal?.let { control -> { cell -> control(transfer, cell) } })
                DetailsMoreActions(nav)
                startStopResult.forEach { Text(it, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                if (transfer.hasError) Text(tr("unified_transfer_detail_panel.an_error_was_reported_inspect_the_owning",
                    "An error was reported. Inspect the owning engine for its cause."),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                if (current && copyOwner != null && transfer.metadataPending == true &&
                    transfer.key.environment == EnvironmentSnapshots.LOCAL) LocalPendingRequestReview(transfer, copyOwner)
            }
            if (hidden) Text(environmentLabel, style = MaterialTheme.typography.titleSmall)
            // Freshness is said where it matters: nothing to add while this is the client's current report.
            if (!current) Text(detail.readState.explanation + if (transfer == null) "" else tr("unified_transfer_detail_panel.values_may_have_changed",
                " Values may have changed."),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!hidden && !current) OnDetailsDashboard { OwningListActions(environmentLabel, onOpenOwningList, onRefreshOwningList) }
            if (!hidden && transfer == null) Text(tr("unified_transfer_detail_panel.no_currently_displayable_details_from_this_exact",
                "No currently displayable details from this exact client."),
                style = MaterialTheme.typography.bodySmall)
            if (!hidden && onOpenOwningList == null && transfer != null) OnDetailsDashboard {
                Text(tr("unified_transfer_detail_panel.this_transfer_is_listed_here_for_reference",
                    "This transfer is listed here for reference. Sign in to its own client to change it."),
                    style = MaterialTheme.typography.bodyMedium)
            }
            if (transfer != null) TransferDetailRecords(detail, transfer, connection, copyOwner, privateOwnerScope, collections, similar)
            if (!hidden && onInspectStall != null) InSection(DetailsSection.DIAGNOSTICS) {
                TransferStallCheck(detail, environmentLabel, copyOwner, onInspectStall, stallCheckInProgress, stallReport, stallCheckError)
            }
            // A file list those controls read for this exact job also informs its media type (on device only).
            if (!hidden && exactServerOperations != null) io.github.gamesbyian.chunks.media.ProvideDetailFileEvidence(
                detail.observation?.key, detail.observation?.originalName, exactServerOperations)
            if (!hidden) localOperations?.invoke()
            // Below the limits, which are what a person comes to this view to change. Observed whichever view is shown.
            if (transfer != null) InSection(DetailsSection.SPEED, always = true) {
                TransferSpeedHistorySection(detail, privateOwnerScope, copyOwner)
                transfer.localPayloadTraffic?.let { LocalPayloadTrafficSection(detail, it, copyOwner) }
            }
            if (!hidden) InSection(DetailsSection.DIAGNOSTICS) {
                TransferTechnicalDetails(detail, environmentLabel, exactEnvironmentLabel, copyOwner, onCheckCapabilities,
                    capabilityCheckInProgress, capabilityCheckError)
                if (current) OwningListActions(environmentLabel, onOpenOwningList, onRefreshOwningList)
            }
            if (transfer != null) InSection(DetailsSection.PIECES, always = true) { PiecesNotRead(nav, detail, transfer, environmentLabel, onOpenOwningList != null) }
            if (!hidden) OnDetailsDashboard(4.dp) { DetailsInlineSections(nav, environmentLabel) }
            if (section != null) EmptyPart(nav, section, environmentLabel)
        }
    }
}

/** Opens the view a card asked for, and returns what Back does in an open view. */
@Composable
private fun detailsShortcutBack(key: UnifiedTransferKey, nav: DetailsNav, onBack: () -> Unit): () -> Unit {
    var direct by rememberSaveable(key.environment.value, key.storedIdentity()) { mutableStateOf(false) }
    val asked = DetailsShortcut.pending?.takeIf { it.key == key }
    LaunchedEffect(asked) {
        if (asked != null) {
            nav.show(asked.section)
            direct = !asked.section.inline
            DetailsShortcut.finish(asked)
        }
    }
    return { if (direct) onBack() else nav.close() }
}

/** Why there is no piece map. Nothing is guessed from the percentage. */
@Composable
private fun PiecesNotRead(nav: DetailsNav, detail: UnifiedTransferDetail, transfer: UnifiedTransferObservation, environmentLabel: String,
                          signedIn: Boolean) {
    // The map itself stands here as another piece of this part.
    if (nav.inline.getValue(DetailsSection.PIECES).size > 1) return
    Text(when {
        transfer.metadataPending == true -> tr("unified_transfer_detail_panel.the_pieces_are_known_once_the_torrents",
            "The pieces are known once the torrent's details have arrived.")
        detail.readState != TransferDetailReadState.CURRENT -> tr("unified_transfer_detail_panel.refresh_to_read_its_pieces_an_old",
            "Refresh {environmentLabel} to read its pieces. An old answer is not shown.",
            environmentLabel)
        !signedIn -> tr("unified_transfer_detail_panel.connect_to_to_read_its_pieces",
            "Connect to {environmentLabel} to read its pieces.",
            environmentLabel)
        // An out-of-date list, or a client that never reports them.
        else -> tr("unified_transfer_detail_panel.gave_no_piece_information_refresh_transfers_and",
            "{environmentLabel} gave no piece information. Refresh Transfers and look again. For aria2 and BiglyBT, read them under " +
            "Diagnostics.",
            environmentLabel)
    }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** What the transfer is, how far it is, and which client has it, with the editors for how Chunks shows it. */
@Composable
private fun TransferDetailHeader(detail: UnifiedTransferDetail, transfer: UnifiedTransferObservation, environmentLabel: String,
                                 environmentHue: EnvironmentHue?, copyOwner: DetailCopyOwner?, naming: TransferNaming?) =
    TransferMediaDetailSection(transfer, naming = naming, identity = {
        SelectableDetailText(copyOwner, listOf(transfer.displayName, transfer.originalName)) {
            Column {
                Text(transfer.displayName, style = TransferTitleStyle, fontSize = 20.sp, lineHeight = 25.sp,
                    modifier = Modifier.semantics { heading() })
                if (transfer.displayName != transfer.originalName)
                    Text(tr("unified_transfer_detail_panel.original_torrent_name",
                        "Original torrent name: {originalName}",
                        transfer.originalName),
                        style = MaterialTheme.typography.bodySmall)
            }
        }
        TransferDetailStatus(transfer, fresh = detail.readState == TransferDetailReadState.CURRENT)
        val client: @Composable (Modifier) -> Unit = { room ->
            Row(room, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EnvironmentDot(environmentHue)
                Text(environmentLabel, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            }
        }
        if (copyOwner != null && transfer.privateRecordKey != null && transfer.metadataPending != true)
            TransferPinControl(transfer, copyOwner, client)
        else client(Modifier.fillMaxWidth())
    })

/** Collections, records and charts Chunks keeps for this transfer, and what its client reports about it. */
@Composable
private fun TransferDetailRecords(
    detail: UnifiedTransferDetail, transfer: UnifiedTransferObservation, connection: ProtocolMoveTarget?,
    copyOwner: DetailCopyOwner?, privateOwnerScope: String?, collections: (@Composable (UnifiedTransferObservation) -> Unit)?,
    similar: (@Composable (UnifiedTransferObservation) -> Unit)?
) {
    if (collections != null) collections(transfer)
    else if (privateOwnerScope != null) {
        DetailsCollections(privateOwnerScope, transfer.key.storedIdentity(), transfer.displayName,
            OutcomeObservation.of(transfer, detail.readState == TransferDetailReadState.CURRENT,
                transfer.key.environment == EnvironmentSnapshots.LOCAL), noteCopyOwner = copyOwner,
            originalName = transfer.originalName, requireEditOwner = true,
            mediaKey = io.github.gamesbyian.chunks.media.MediaTransferKey.of(transfer.key),
            localRegistration = transfer.localRegistration?.takeIf {
                transfer.key.environment == EnvironmentSnapshots.LOCAL && !transfer.localIdentityUnresolved &&
                    transfer.metadataPending != true && detail.readState == TransferDetailReadState.CURRENT
            })
    }
    InSection(DetailsSection.STORAGE) {
        SettingsCard { SelectableDetailText(copyOwner, transfer.sizeBytes to transfer.reportedSaveFolder) { TransferStorageFacts(transfer) } }
    }
    // These keep what Details observes while it is open, whichever view is shown.
    InSection(DetailsSection.HISTORY, always = true) {
        val commands = rememberTransferCommandHistory(transfer.key)
        TransferChangeRecordSection(detail, commands, privateOwnerScope, copyOwner)
        TransferActionSection(commands?.actions.orEmpty(), copyOwner)
        TransferSeenSection(transfer.key, copyOwner)
    }
    InSection(DetailsSection.PEERS) { TransferSwarmHealthSection(detail, copyOwner) }
    InSection(DetailsSection.DIAGNOSTICS, always = true) {
        SettingsCard { SelectableDetailText(copyOwner, transfer) { TransferDetailFacts(transfer) } }
        SlowDownloadDiagnosisSection(detail, LocalSaveFolderFreeSpace.reportedReaderFor(detail, connection),
            LocalSaveFolderFreeSpace.readerFor(detail, connection))
    }
    if (similar != null) InSection(DetailsSection.COPY) { similar(transfer) }
}

/** Ways back to the owning client's own list. Neither starts, stops or changes anything. */
@Composable
private fun OwningListActions(environmentLabel: String, onOpen: (() -> Unit)?, onRefresh: (() -> Unit)?) {
    if (onOpen != null || onRefresh != null) DetailActions(listOfNotNull(onOpen, onRefresh).size) { cell ->
        if (onOpen != null) OutlinedButton(onClick = onOpen, modifier = cell) {
            GlyphLabel(R.drawable.chunks_glyph_transfers, tr("unified_transfer_detail_panel.open_transfers",
                "Open {environmentLabel} transfers",
                environmentLabel))
        }
        if (onRefresh != null) OutlinedButton(onClick = onRefresh, modifier = cell) {
            GlyphLabel(R.drawable.chunks_glyph_refresh, tr("unified_transfer_detail_panel.refresh",
                "Refresh {environmentLabel}",
                environmentLabel))
        }
    }
}

/** One read-only look at this exact transfer on its signed-in client: no Start, retry, file change or cleanup. */
@Composable
private fun TransferStallCheck(detail: UnifiedTransferDetail, environmentLabel: String, copyOwner: DetailCopyOwner?,
                               onInspect: () -> Unit, inProgress: Boolean, report: RemoteStallEvidence?, error: String?) = SettingsCard {
    ReadWhenShown(ready = !inProgress) { onInspect() }
    PartRead(tr("unified_transfer_detail_panel.why_is_this_transfer_inactive", "Why is this transfer inactive?"), if (inProgress) tr("unified_transfer_detail_panel.inspecting_this_transfer_on_without_changing_it",
        "Inspecting this transfer on {environmentLabel} without changing it",
        environmentLabel)
        else tr("unified_transfer_detail_panel.inspect_this_transfer_on_without_changing_it",
            "Inspect this transfer on {environmentLabel} without changing it",
            environmentLabel), enabled = !inProgress, tag = null, onClick = onInspect)
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (inProgress) Text(tr("unified_transfer_detail_panel.inspecting", "Inspecting…"), style = MaterialTheme.typography.bodySmall)
        error?.let {
            SelectableDetailText(copyOwner, it) {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
        report?.takeIf { it.hash.equals(detail.key.infoHash, ignoreCase = true) }?.let { evidence ->
            val values = listOf(
                evidence.explanation(),
                tr("unified_transfer_detail_panel.remote_client_requested_start_engine_active_torrent",
                    "Remote client requested Start: {started}; engine active: {active}; torrent open: {open}; metadata placeholder: " +
                    "{awaitingMetadata}; hash checking: {hashChecking}; hash-check failure: {hashCheckFailed}; hashing phase: " +
                    "{hashingPhase}.",
                    evidence.started, evidence.active, evidence.open, evidence.awaitingMetadata?.toString() ?: tr("common.unknown", "unknown"), evidence.hashChecking?.toString() ?: tr("common.unknown", "unknown"), evidence.hashCheckFailed?.toString() ?: tr("common.unknown", "unknown"), evidence.hashingPhase?.toString() ?: tr("common.unknown", "unknown")),
                tr("unified_transfer_detail_panel.client_message_classification_raw_messages_and_tracker",
                    "Client message classification: {messageClassName}. Raw messages and tracker details are withheld.",
                    evidence.messageClass.name),
                tr("unified_transfer_detail_panel.this_is_a_momentary_engine_observation_not",
                    "This is a momentary engine observation, not proof of peer bytes or storage writes.")
            )
            SelectableDetailText(copyOwner, evidence) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    values.forEachIndexed { index, value ->
                        Text(value, style = if (index == 0) MaterialTheme.typography.bodyMedium
                            else MaterialTheme.typography.bodySmall)
                    }
                }
            }
            CopyDetailValue(copyOwner, tr("unified_transfer_detail_panel.copy_transfer_state_check", "Copy transfer state check"), values.joinToString("\n"))
        }
    }
}

/** Exact identity, times and what this client can do. */
@Composable
private fun TransferTechnicalDetails(detail: UnifiedTransferDetail, environmentLabel: String, exactEnvironmentLabel: String?,
                                     copyOwner: DetailCopyOwner?, onCheckCapabilities: (() -> Unit)?,
                                     capabilityCheckInProgress: Boolean, capabilityCheckError: String?) = SettingsCard {
    Text(tr("unified_transfer_detail_panel.technical_details", "Technical details"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    SelectableDetailText(copyOwner, detail.key) {
        val label = if (detail.key.environment == EnvironmentSnapshots.LOCAL) tr("unified_transfer_detail_panel.local_transfer_id",
            "Local transfer ID") else tr("unified_transfer_detail_panel.exact_infohash",
            "Exact infohash")
        Text("$label: ${detail.key.displayedClientId}", style = MaterialTheme.typography.bodySmall)
    }
    val observation = detail.observation
    if (copyOwner != null && observation != null)
        TransferDetailCopyMenu(copyOwner, observation, detail.observedAtEpochMillis)
    // Two instances on one host share a short name only if unique; technical
    // details still prove exactly which client this observation belongs to.
    exactEnvironmentLabel?.takeIf { it != environmentLabel }?.let {
        Text(tr("unified_transfer_detail_panel.exact_client", "Exact client: {value}", it), style = MaterialTheme.typography.bodySmall)
    }
    val dates = listOfNotNull(
        observation?.addedAtEpochMillis?.let { tr("common.added", "Added") to it },
        observation?.finishedAtEpochMillis?.let { tr("common.finished", "Finished") to it },
        detail.observedAtEpochMillis?.let { tr("unified_transfer_detail_panel.last_observed", "Last observed") to it }
    )
    if (dates.isNotEmpty()) SelectableDetailText(copyOwner, dates) {
        Column {
            val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
            dates.forEach { (label, timestamp) ->
                Text("$label: ${format.format(Date(timestamp))}", style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.exactValues { time(label, timestamp) })
            }
        }
    }
    if (onCheckCapabilities != null) {
        ReadWhenShown(ready = !capabilityCheckInProgress) { onCheckCapabilities() }
        PartRead(tr("unified_transfer_detail_panel.capabilities_in_this_client", "Capabilities in this client"), if (capabilityCheckInProgress) tr("unified_transfer_detail_panel.checking_capabilities_for",
            "Checking capabilities for {environmentLabel}",
            environmentLabel)
            else tr("unified_transfer_detail_panel.check_capabilities_for", "Check capabilities for {environmentLabel}", environmentLabel), enabled = !capabilityCheckInProgress, tag = null, onClick = onCheckCapabilities)
        if (capabilityCheckInProgress) Text(tr("unified_transfer_detail_panel.checking_capabilities", "Checking capabilities…"), style = MaterialTheme.typography.bodySmall)
    } else Text(tr("unified_transfer_detail_panel.capabilities_in_this_client", "Capabilities in this client"), style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { heading() })
    Text(tr("unified_transfer_detail_panel.read_only_evidence_an_advertised_or_built",
        "Read-only evidence. An advertised or built-in capability does not prove a command succeeded."),
        style = MaterialTheme.typography.bodySmall)
    // The container stays mounted while a probe is in flight. TalkBack
    // receives the replacement evidence/failure; stale prior probe
    // results cannot be silently represented as this attempt's result.
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        capabilityCheckError?.let { error ->
            SelectableDetailText(copyOwner, error) {
                Text(tr("unified_transfer_detail_panel.capability_check_could_not_be_completed",
                    "Capability check could not be completed: {error}",
                    error),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
        val visibleCapabilities = detail.operations.filter { it.operation != EnvironmentOperation.LIST }
        if (visibleCapabilities.isNotEmpty()) SelectableDetailText(copyOwner, visibleCapabilities) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                visibleCapabilities.forEach { operation ->
                    Text(detailFact(operation.operation.label + ": ", operation.explanation, strongLabel = true),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** Status, progress and traffic first, drawn exactly as on the transfer card. Every word stays in the facts below. */
@Composable
private fun TransferDetailStatus(transfer: UnifiedTransferObservation, fresh: Boolean) {
    val tone = combinedStatusTone(transfer)
    transfer.progressPpm?.let {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ChunkedProgressBar(it / 1_000_000f, Modifier.weight(1f), tone = tone, fresh = fresh, height = ChunksProgressStyle.DetailHeight,
                chunkEnds = TransferProgressChunks.of(transfer.privateRecordKey),
                shape = TransferProgressChunks.shape(transfer.privateRecordKey))
            Text("${it / 10_000}%", style = TransferTitleStyle, maxLines = 1)
        }
    }
    // Only what the bar can't say itself. The full reported state is with the facts below.
    val note = listOfNotNull(when {
        transfer.hasError -> tr("unified_transfer_detail_panel.error_reported", "Error reported")
        transfer.metadataPending == true -> if (transfer.started == false) tr("unified_transfer_detail_panel.stopped_waiting_for_metadata",
            "Stopped, waiting for metadata") else tr("common.waiting_for_metadata",
            "Waiting for metadata")
        transfer.started == false -> tr("common.stopped_2", "Stopped")
        transfer.progressPpm == null -> tr("common.progress_unknown", "Progress unknown")
        else -> null
    }, transfer.sizeBytes?.let { io.github.gamesbyian.chunks.model.Units.bytes(it) }, transfer.finishedIn?.let { tr("common.finished_in",
        "Finished in {value}",
        it) },
        if (fresh) null else tr("unified_transfer_detail_panel.last_known", "Last known")).joinToString(" · ")
    if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall,
        color = if (transfer.hasError) MaterialTheme.colorScheme.error else ChunksColors.TextSecondary)
    if (transfer.downloadBytesPerSecond != null || transfer.uploadBytesPerSecond != null)
        TransferMetrics(transfer.downloadBytesPerSecond, transfer.uploadBytesPerSecond,
            ratioThousandths = transfer.ratioThousandths, peers = transfer.peers, fresh = fresh)
}

@Composable
private fun TransferDetailFacts(transfer: UnifiedTransferObservation) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(transferAtAGlance(transfer), style = MaterialTheme.typography.bodyMedium)
        val state = when (transfer.started) {
            true -> tr("unified_transfer_detail_panel.start_state_set_peer_activity_has_not",
                "Start state set; peer activity has not been verified.")
            false -> tr("unified_transfer_detail_panel.stopped_in_the_last_observed_list", "Stopped in the last observed list.")
            null -> tr("unified_transfer_detail_panel.start_stop_state_unknown", "Start/Stop state unknown.")
        }
        Text(state, style = MaterialTheme.typography.bodyMedium)
        val progress = transfer.progressPpm?.let {
            String.format(Locale.ROOT, "%.1f%%", it / 10_000.0)
        } ?: "unknown"
        Text(detailFact(tr("unified_transfer_detail_panel.progress", "Progress: "), progress), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { percent(tr("common.progress", "Progress"), transfer.progressPpm) })
        Text(detailFact(tr("unified_transfer_detail_panel.download_rate", "Download rate: "), (transfer.downloadBytesPerSecond?.let {
            io.github.gamesbyian.chunks.model.Units.bytes(it) + "/s"
        } ?: tr("common.not_reported", "not reported"))), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { rate(tr("unified_transfer_detail_panel.download_rate_2", "Download rate"), transfer.downloadBytesPerSecond) })
        Text(detailFact(tr("unified_transfer_detail_panel.upload_rate", "Upload rate: "), (transfer.uploadBytesPerSecond?.let {
            io.github.gamesbyian.chunks.model.Units.bytes(it) + "/s"
        } ?: tr("common.not_reported", "not reported"))), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { rate(tr("unified_transfer_detail_panel.upload_rate_2", "Upload rate"), transfer.uploadBytesPerSecond) })
        Text(detailFact(tr("unified_transfer_detail_panel.peers", "Peers: "), (transfer.peers?.toString() ?: tr("common.not_reported", "not reported"))),
            style = MaterialTheme.typography.bodyMedium)
        val exactRatio = Modifier.exactValues { ratio(tr("unified_transfer_detail_panel.share_ratio", "Share ratio"), transfer.ratioThousandths?.toLong()) }
        transfer.ratioThousandths?.let { RatioBadge(it, exactRatio, tr("unified_transfer_detail_panel.share_ratio_2", "Share ratio: ")) }
            ?: Text(detailFact(tr("unified_transfer_detail_panel.share_ratio_2", "Share ratio: "), tr("common.not_reported", "not reported")), exactRatio, style = MaterialTheme.typography.bodyMedium)
    }
}

/** How big it is and where its client says it is. */
@Composable
private fun TransferStorageFacts(transfer: UnifiedTransferObservation) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(detailFact(tr("unified_transfer_detail_panel.size", "Size: "), (transfer.sizeBytes?.let { io.github.gamesbyian.chunks.model.Units.bytes(it) }
            ?: "unknown")), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), transfer.sizeBytes) })
        WithHelp(tr("unified_transfer_detail_panel.the_save_folder", "the save folder"), tr("unified_transfer_detail_panel.this_is_where_the_client_says_the",
            "This is where the client says the files are. Chunks has not checked that they are there, can be read or may be deleted.")) {
            Text(detailFact(tr("unified_transfer_detail_panel.save_folder", "Save folder: "), (transfer.reportedSaveFolder ?: tr("common.not_reported", "not reported"))), style = MaterialTheme.typography.bodyMedium)
        }
        // A remote client's own completed payload can be handed to a Sonarr or Radarr that is set up, as a Copy-only scan.
        val reportedFolder = transfer.reportedSaveFolder?.takeIf { it.isNotBlank() }
        if (reportedFolder != null && transfer.progressPpm == 1_000_000 &&
            transfer.key.environment != EnvironmentSnapshots.LOCAL)
            io.github.gamesbyian.chunks.MediaManagerDetailsHandoff(reportedFolder, transfer.originalName,
                transfer.key.infoHash.takeIf { it.length == 40 }, transfer.clientLabels)
    }
}

/** One fact in the same words as before: quiet label, strong value. */
@Composable
private fun detailFact(label: String, value: String, strongLabel: Boolean = false) = androidx.compose.ui.text.buildAnnotatedString {
    val quiet = androidx.compose.ui.text.SpanStyle(color = ChunksColors.TextSecondary)
    val strong = androidx.compose.ui.text.SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
    append(label)
    addStyle(if (strongLabel) strong else quiet, 0, label.length)
    append(value)
    addStyle(if (strongLabel) quiet else strong, label.length, length)
}

/** Two across, or the whole row for a single action whose label names a client. */
@Composable
private fun DetailActions(count: Int, content: @Composable (Modifier) -> Unit) =
    if (count > 1) ResponsiveActionGroup(maxColumns = 2, content = content)
    else content(Modifier.fillMaxWidth().heightIn(min = 48.dp))

/**
 * User-facing state is derived only from the same exact-environment observation
 * as the technical facts. Rates are reports, not verified peer-byte movement;
 * a started flag never establishes seeding or successful download.
 */
internal fun transferAtAGlance(transfer: UnifiedTransferObservation): String = when {
    transfer.hasError -> tr("unified_transfer_detail_panel.needs_attention_an_error_was_reported",
        "Needs attention: an error was reported.")
    transfer.metadataPending == true && transfer.started == false -> tr("unified_transfer_detail_panel.stopped_magnet_metadata_pending",
        "Stopped; magnet metadata pending.")
    transfer.metadataPending == true -> tr("unified_transfer_detail_panel.fetching_magnet_metadata_payload_progress_unknown",
        "Fetching magnet metadata; payload progress unknown.")
    transfer.progressPpm == 1_000_000 && transfer.started == false ->
        tr("unified_transfer_detail_panel.download_complete_stopped_in_the_last_report", "Download complete; stopped in the last report.")
    transfer.started == false -> tr("unified_transfer_detail_panel.stopped_in_the_last_report", "Stopped in the last report.")
    transfer.progressPpm == 1_000_000 && (transfer.uploadBytesPerSecond ?: 0L) > 0L ->
        tr("unified_transfer_detail_panel.download_complete_upload_activity_reported", "Download complete; upload activity reported.")
    transfer.progressPpm == 1_000_000 ->
        tr("unified_transfer_detail_panel.download_complete_sharing_activity_not_confirmed",
            "Download complete; sharing activity not confirmed.")
    (transfer.downloadBytesPerSecond ?: 0L) > 0L -> tr("unified_transfer_detail_panel.download_activity_reported",
        "Download activity reported.")
    transfer.started == true -> tr("unified_transfer_detail_panel.started_download_activity_not_confirmed",
        "Started; download activity not confirmed.")
    else -> tr("unified_transfer_detail_panel.current_activity_unknown", "Current activity unknown.")
}
