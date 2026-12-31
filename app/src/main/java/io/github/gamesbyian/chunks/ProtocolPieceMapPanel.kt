package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugePieceStates
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.ReportedPieceMap
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.receiptHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun QBittorrentRegistrationPanel(
    profile: CombinedReadOnlyProtocolProfile,
    registration: io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity,
    active: Boolean?, documentPicker: QBittorrentDocumentPicker?, metadataPending: Boolean, lookupActive: Boolean, refresh: () -> Unit,
    copyOwner: DetailCopyOwner? = null, folderPicker: RemotePathFolderPicker? = null,
    others: List<ProtocolMoveTarget> = emptyList(), waiting: Boolean = false,
    ownerCurrent: () -> Boolean
) {
    // Outlives the registration, because moving the files changes it, and the run controls, which a check hides.
    val fileCheck = remember(profile.identityWitness, registration.identity) { ClientFileCheckState() }
    val checked = remember(profile.identityWitness, registration) {
        (profile.operations?.invoke()?.client as? QBittorrentClient)
            ?.let { io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView(it, registration) }
    }
    if (checked != null) ClientFileCheckPanel(fileCheck, checked, registration.locator, profile.label, canCheck = false,
        enabled = false, ownerCurrent = ownerCurrent, check = {}, finished = refresh)
    if (fileCheck.moved) Text(tr("protocol_piece_map_panel.reports_the_new_folder_to_make_sure",
        "{profileLabel} reports the new folder. To make sure every file arrived whole, settle the request below, then use Check " +
        "downloaded files. Until then, do not remove anything from the old folder.",
        profile.label))
    key(profile.identityWitness, registration, metadataPending, lookupActive) {
        InSection(DetailsSection.DIAGNOSTICS) {
            Text(tr("protocol_piece_map_panel.qbittorrent_reports_these_hashes", "qBittorrent reports these hashes."))
            registration.identity.v1?.let { Text(tr("protocol_piece_map_panel.v1_info_hash", "v1 info hash {value}", it)) }
            Text(tr("protocol_piece_map_panel.v2_info_hash", "v2 info hash {v2}", registration.identity.v2))
            Text(tr("protocol_piece_map_panel.api_locator", "API locator {locator}", registration.locator))
        }
        QBittorrentRunControl(profile, registration, (active ?: true.takeIf { waiting }).takeUnless { metadataPending }, refresh, ownerCurrent,
            documentPicker = documentPicker, stopLookup = metadataPending && lookupActive,
            startLookup = metadataPending && !lookupActive && active == false, copyOwner = copyOwner, fileCheck = fileCheck)
        ReportedAnnounceControls(profile, registration, active == true, ownerCurrent)
        if (metadataPending) {
            OnDetailsDashboard {
                Text(tr("protocol_piece_map_panel.waiting_for_metadata_qbittorrent_reports_the_magnet",
                    "Waiting for metadata. qBittorrent reports the magnet topics only."))
                OutlinedButton(onClick = { if (ownerCurrent()) refresh() }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("protocol_piece_map_panel.refresh_registration", "Refresh registration"))
                }
            }
        } else {
            ReportedDefinitionControls(profile, registration, ownerCurrent)
            InSection(DetailsSection.COPY) {
                ReportedToLocalCopyControl(profile, registration, ownerCurrent)
                LocalToClientFillControl(profile, registration, ownerCurrent)
                profile.operations?.let { create ->
                    ServerToServerFillControl(registration.identity, profile.label, profile.host, registration, current = ownerCurrent(),
                        complete = false, others = others, createClient = { create().client }, isOwnerCurrent = ownerCurrent)
                }
            }
            if (folderPicker != null) InSection(DetailsSection.STORAGE) {
                ReportedFilesOnThisDevice(profile, registration, copyOwner, folderPicker, ownerCurrent)
            }
        }
    }
}

/** The same tracker request and stall watch a v1 job gets, bound to this job's full identity. */
@Composable
private fun ReportedAnnounceControls(
    profile: CombinedReadOnlyProtocolProfile, registration: io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity,
    active: Boolean, ownerCurrent: () -> Boolean
) {
    val create = profile.operations ?: return
    val client = remember(profile.identityWitness, registration) {
        (create().client as? QBittorrentClient)?.let { QBittorrentReportedClient(it, registration) }
    } ?: return
    InSection(DetailsSection.PEERS) {
        RemoteAnnounceControl(registration.locator, profile.label, profile.id, current = ownerCurrent(), client = client,
            identity = registration.receiptHash, ownerCurrent = ownerCurrent)
    }
    InSection(DetailsSection.DIAGNOSTICS) {
        RemoteStallControl(registration.locator, profile.label, profile.id, running = active, current = ownerCurrent(),
            client = client, ownerCurrent = ownerCurrent)
    }
}

/** The same mapped-folder check a v1 job gets, bound to this job's full identity. */
@Composable
private fun ReportedFilesOnThisDevice(
    profile: CombinedReadOnlyProtocolProfile, registration: io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity,
    copyOwner: DetailCopyOwner?, folderPicker: RemotePathFolderPicker, ownerCurrent: () -> Boolean
) {
    val create = profile.operations ?: return
    val client = remember(profile.identityWitness, registration) { create().client } as? QBittorrentClient ?: return
    RemoteFilesOnThisDevice(registration.locator, profile.label, profile.id, current = ownerCurrent(), client = client,
        registered = registration.identity, transfer = { client.reportedTransfer(registration) },
        copyOwner = copyOwner, folderPicker = folderPicker)
}

@Composable
private fun ReportedDefinitionControls(
    profile: CombinedReadOnlyProtocolProfile,
    registration: io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity,
    ownerCurrent: () -> Boolean
) {
    InSection(DetailsSection.SHARE) {
        Text(tr("protocol_piece_map_panel.reviewing_sharing_reads_the_private_definition_twice",
            "Reviewing sharing reads the private definition twice, whether or not the transfer is running. Sharing or copying checks " +
            "them again. Nothing is sent to another app until you choose an action."))
        VerifiedV2ShareReview(registration, ownerCurrent) {
            val operations = profile.operations?.invoke() ?: return@VerifiedV2ShareReview null
            val client = operations.client as? QBittorrentClient ?: return@VerifiedV2ShareReview null
            val version = operations.session().version
            if (!ownerCurrent()) return@VerifiedV2ShareReview null
            val copy = client.trackerlessShareCopy(registration, version) ?: return@VerifiedV2ShareReview null
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                LocalV2Share.fromTrackerlessCopy(copy, registration.identity)
            }
        }
        VerifiedV2AddressedShare(registration, ownerCurrent) {
            val operations = profile.operations?.invoke() ?: return@VerifiedV2AddressedShare null
            val client = operations.client as? QBittorrentClient ?: return@VerifiedV2AddressedShare null
            val version = operations.session().version
            if (!ownerCurrent()) return@VerifiedV2AddressedShare null
            val copy = client.addressedShareCopy(registration, version) ?: return@VerifiedV2AddressedShare null
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                V2AddressedShare.of(copy, registration.identity)
            }
        }
    }
    InSection(DetailsSection.PIECES) {
        Text(tr("protocol_piece_map_panel.for_paused_downloads_on_qbittorrent_4_6",
            "For paused downloads on qBittorrent 4.6.3 and stopped transfers on 5.1.0, 5.1.2, 5.1.4 and 5.3.1, review piece states to " +
            "check the exported definition. The private definition is read for this check and is not saved."))
        RemotePieceMapReport(PieceSource.QBITTORRENT, registration.locator, ownerCurrent) {
            val operations = profile.operations?.invoke() ?: return@RemotePieceMapReport null
            val client = operations.client as? QBittorrentClient ?: return@RemotePieceMapReport null
            val version = operations.session().version
            if (!ownerCurrent()) null else client.readPieceMap(registration.locator, version, registration)
        }
    }
}

@Composable
internal fun ProtocolPieceMapPanel(
    client: TorrentClient, sessionVersion: String, exactHash: String,
    generation: String, ownerCurrent: () -> Boolean
) {
    val source = when {
        client is QBittorrentClient && sessionVersion in QBittorrentClient.reportVersions -> PieceSource.QBITTORRENT
        client is TransmissionClient && sessionVersion in TransmissionClient.pieceMapVersions -> PieceSource.TRANSMISSION
        client is DelugeClient && sessionVersion in DelugePieceStates.versions -> PieceSource.DELUGE
        else -> {
            if (LocalDetailsNav.current != null) InSection(DetailsSection.PIECES) {
                Text(tr("protocol_piece_map_panel.this_client_or_its_version_doesnt_tell",
                    "This client or its version doesn't tell Chunks which pieces it has."),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return
        }
    }
    key(client, sessionVersion, exactHash, generation) {
        RemotePieceMapReport(source, exactHash, ownerCurrent) {
            when (client) {
                is QBittorrentClient -> client.readPieceMap(exactHash, sessionVersion)
                is TransmissionClient -> client.readPieceMap(exactHash, sessionVersion)
                is DelugeClient -> client.readPieceMap(exactHash, sessionVersion)
                else -> null
            }
        }
    }
}

@Composable
internal fun RTorrentPieceMapPanel(remote: RTorrentRemote, exactHash: String, active: Boolean, ownerCurrent: () -> Boolean) {
    key(remote, exactHash, active) {
        RemotePieceMapReport(PieceSource.RTORRENT, exactHash, ownerCurrent) { remote.readPieceMap(exactHash, active) }
    }
}

/** O068: whose word a remote piece state is. Only the pieces of a transfer on this device are checked by Chunks. */
internal fun remotePieceBasis(client: String) = tr("protocol_piece_map_panel.this_is_s_own_record_of_the",
    "This is {client}'s own record of the pieces it checked when it stored them. Chunks has not read these files. For a fresh answer, " +
    "ask {client} to check the files, then refresh.",
    client)

private enum class PieceSource(
    private val titleMessage: Message, val includesRequests: Boolean, private val unavailableMessage: Message, val includesAvailability: Boolean = false
) {
    QBITTORRENT(Message { "qBittorrent" }, true, message("protocol_piece_map_panel.could_not_confirm_piece_states_v2_and",
        "Could not confirm piece states. V2 and hybrid review requires a stopped job, a complete definition and matching file layout. " +
        "Multi-file review supports up to 256 nonempty wanted files.")),
    TRANSMISSION(message("common.transmission", "Transmission"), false,
        message("protocol_piece_map_panel.piece_states_are_unavailable_transmission_needs_two",
            "Piece states are unavailable. Transmission needs two matching reads of checked pieces. Try again after checking or " +
            "pausing the transfer.")),
    DELUGE(message("common.deluge", "Deluge"), true,
        message("protocol_piece_map_panel.current_deluge_piece_states_could_not_be",
            "Current Deluge piece states could not be confirmed. The review requires a WebUI dedicated to this client."),
        includesAvailability = true),
    RTORRENT(Message { "rTorrent" }, false,
        message("protocol_piece_map_panel.piece_states_are_unavailable_use_rtorrent_0",
            "Piece states are unavailable. Use rTorrent 0.9.8 or 0.16.17 with an open, checked v1 transfer. If progress changed " +
            "during the read, try again."));
    val title: String get() = titleMessage.text
    val unavailable: String get() = unavailableMessage.text
}

@Composable
private fun RemotePieceMapReport(source: PieceSource, transfer: String, ownerCurrent: () -> Boolean, load: suspend () -> ReportedPieceMap?) {
    val lease by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var observed by remember { mutableStateOf<ReportedPieceMap?>(null) }
    val details = LocalDetailsNav.current != null

    fun check() {
        if (!lease() || busy) return
        opened = true
        busy = true
        failed = false
        scope.launch {
            try {
                val map = withTimeoutOrNull(25_000) { load() }
                if (lease() && map != null) observed = map
                failed = map == null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    InSection(DetailsSection.PIECES) {
        // qBittorrent may export the private definition, so wait for explicit retrieval.
        if (source != PieceSource.QBITTORRENT) ReadWhenShown { check() }
        PartRead(tr("protocol_piece_map_panel.piece_states", "Piece states"), if (opened) tr("protocol_piece_map_panel.refresh_piece_states", "Refresh piece states") else tr("protocol_piece_map_panel.review_piece_states",
            "Review piece states…"), !busy, null) { check() }
        val map = observed.takeIf { lease() }
        if (opened) when {
            busy -> Text(tr("protocol_piece_map_panel.reading_piece_states", "Reading {sourceTitle} piece states…", source.title))
            map == null -> Text(source.unavailable, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            failed -> Text(tr("common.refresh_unavailable_showing_the_last_read", "Refresh unavailable · showing the last read"), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (map != null) RemotePieceGrid(source, transfer, map)
        if (!details && map != null) RemotePieceDiagnostics(source, map) { lease() && observed === map }
    }
    if (details) InSection(DetailsSection.DIAGNOSTICS) {
        val map = observed.takeIf { lease() }
        if (map != null) RemotePieceDiagnostics(source, map) { lease() && observed === map }
    }
}

private fun pieceSummary(source: PieceSource, map: ReportedPieceMap): String =
    tr("protocol_piece_map_panel.of_pieces_downloaded_report",
        "{sumOf} of {pieceCount} {source, select, yes {pieces downloaded} other {pieces verified}} · {sourceTitle} report",
        map.ranges.sumOf { it.downloaded }, map.pieceCount, source == PieceSource.QBITTORRENT, source.title)

@Composable
private fun RemotePieceGrid(source: PieceSource, transfer: String, map: ReportedPieceMap) {
    val verified = ColourRole.PIECE_VERIFIED.or(ChunksColors.PurpleLight)
    val downloading = ColourRole.PIECE_REQUESTED.or(ChunksColors.Green)
    val available = ColourRole.PIECE_AVAILABLE.color
    val counts = remember(map) {
        Triple(map.ranges.sumOf { it.inProgress }, map.ranges.sumOf { it.availableNotDownloaded },
            map.ranges.sumOf { it.notDownloaded - it.availableNotDownloaded })
    }
    Text(pieceSummary(source, map), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    PieceGrid(transfer, remember(map, verified, downloading, available) {
        map.ranges.map { range ->
            PieceCell(range.start, range.size, listOf(verified to range.downloaded,
                downloading to range.inProgress, available to range.availableNotDownloaded))
        }
    }, ColourRole.PIECE_MISSING.color)
    val legend = buildList {
        if (source.includesRequests) add(tr("protocol_piece_map_panel.in_progress", "{countsFirst} in progress", counts.first))
        if (source.includesAvailability) add(tr("protocol_piece_map_panel.available", "{second} available", counts.second))
        add(tr("protocol_piece_map_panel.without_a_known_source",
            "{third} {includesAvailability, select, yes {without a known source} other {absent}}",
            counts.third, source.includesAvailability))
        if (!source.includesAvailability) add(tr("protocol_piece_map_panel.peer_availability_unknown", "peer availability unknown"))
    }
    Text(legend.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun RemotePieceDiagnostics(source: PieceSource, map: ReportedPieceMap, current: () -> Boolean) {
    var page by remember(map) { mutableStateOf(0) }
    val selectedPage = page
    val clipboard = rememberInformationClipboard(map to selectedPage, sensitive = true) { current() && page == selectedPage }
    val lines = remember(source, map, page) {
        map.ranges.drop(page * 16).take(16).map { range ->
            val name = if (range.size == 1) tr("protocol_piece_map_panel.piece", "Piece {start}", range.start + 1)
                else tr("protocol_piece_map_panel.pieces", "Pieces {start}–{start2}", range.start + 1, range.start + range.size)
            when {
                source.includesAvailability -> tr("protocol_piece_map_panel.verified_downloading_known_available_missing_with_no",
                    "{name} · {downloaded} verified · {inProgress} downloading · {availableNotDownloaded} known available · " +
                    "{notDownloaded} missing with no known source",
                    name, range.downloaded, range.inProgress, range.availableNotDownloaded, range.notDownloaded - range.availableNotDownloaded)
                source.includesRequests -> tr("protocol_piece_map_panel.downloaded_requested_or_downloading_not_downloaded",
                    "{name} · {downloaded} downloaded · {inProgress} requested or downloading · {notDownloaded} not downloaded",
                    name, range.downloaded, range.inProgress, range.notDownloaded)
                else -> tr("protocol_piece_map_panel.reported_verified_absent",
                    "{name} · {downloaded} reported verified · {notDownloaded} absent",
                    name, range.downloaded, range.notDownloaded)
            }
        }
    }
    Text(remotePieceBasis(source.title), style = MaterialTheme.typography.bodySmall)
    Text(tr("common.cells_follow_torrent_order_colours_in_a",
        "Cells follow torrent order. Colours in a mixed cell show counts within its range."),
        style = MaterialTheme.typography.bodySmall)
    SelectableInformation(clipboard) {
        Column {
            map.definition?.let { identity ->
                identity.v1?.let { Text(tr("protocol_piece_map_panel.v1_info_hash", "v1 info hash {value}", it)) }
                Text(tr("protocol_piece_map_panel.v2_info_hash", "v2 info hash {v2}", identity.v2))
                Text(tr("protocol_piece_map_panel.the_exported_definition_matches_piece_states_are",
                    "The exported definition matches. Piece states are reported by the client."))
            }
            Text(pieceSummary(source, map))
            lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
    OutlinedButton(onClick = { clipboard.copy((listOf(pieceSummary(source, map)) + lines).joinToString("\n")) },
        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("protocol_piece_map_panel.copy_reviewed_piece_states",
            "Copy reviewed piece states")) }
    PieceDiagnosticPages(page, map.ranges.size) { page = it }
}

@Composable
internal fun PieceDiagnosticPages(page: Int, ranges: Int, onPage: (Int) -> Unit) {
    if (ranges > 16) ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { onPage(page - 1) }, enabled = page > 0, modifier = place) { Text(tr("protocol_piece_map_panel.previous_ranges",
            "Previous ranges")) }
        OutlinedButton(onClick = { onPage(page + 1) }, enabled = (page + 1) * 16 < ranges,
            modifier = place) { Text(tr("protocol_piece_map_panel.next_ranges", "Next ranges")) }
    }
}
