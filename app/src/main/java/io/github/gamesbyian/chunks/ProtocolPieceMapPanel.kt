package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
    if (fileCheck.moved) Text("${profile.label} reports the new folder. To make sure every file arrived whole, settle the request " +
        "below, then use Check downloaded files. Until then, do not remove anything from the old folder.")
    key(profile.identityWitness, registration, metadataPending, lookupActive) {
        InSection(DetailsSection.DIAGNOSTICS) {
            Text("qBittorrent reports these hashes.")
            registration.identity.v1?.let { Text("v1 info hash $it") }
            Text("v2 info hash ${registration.identity.v2}")
            Text("API locator ${registration.locator}")
        }
        QBittorrentRunControl(profile, registration, (active ?: true.takeIf { waiting }).takeUnless { metadataPending }, refresh, ownerCurrent,
            documentPicker = documentPicker, stopLookup = metadataPending && lookupActive,
            startLookup = metadataPending && !lookupActive && active == false, copyOwner = copyOwner, fileCheck = fileCheck)
        ReportedAnnounceControls(profile, registration, active == true, ownerCurrent)
        if (metadataPending) {
            OnDetailsDashboard {
                Text("Waiting for metadata. qBittorrent reports the magnet topics only.")
                OutlinedButton(onClick = { if (ownerCurrent()) refresh() }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Refresh registration")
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
        Text("Reviewing sharing reads the private definition twice, whether or not the transfer is running. " +
            "Sharing or copying checks them again. Nothing is sent to another app until you choose an action.")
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
        Text("For paused downloads on qBittorrent 4.6.3 and stopped transfers on 5.1.0, 5.1.2, 5.1.4 and 5.3.1, review piece states to check the exported definition. " +
            "The private definition is read for this check and is not saved.")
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
            if (LocalDetailsNav.current != null) Text("This client or its version doesn't tell Chunks which pieces it has.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
internal fun remotePieceBasis(client: String) = "This is $client's own record of the pieces it checked when it stored them. " +
    "Chunks has not read these files. For a fresh answer, ask $client to check the files, then refresh."

private enum class PieceSource(
    val title: String, val includesRequests: Boolean, val unavailable: String, val includesAvailability: Boolean = false
) {
    QBITTORRENT("qBittorrent", true, "Could not confirm piece states. V2 and hybrid review requires a stopped job, a complete definition and matching file layout. Multi-file review supports up to 256 nonempty wanted files."),
    TRANSMISSION("Transmission", false,
        "Piece states are unavailable. Transmission needs two matching reads of checked pieces. Try again after checking or pausing the transfer."),
    DELUGE("Deluge", true,
        "Current Deluge piece states could not be confirmed. The review requires a WebUI dedicated to this client.",
        includesAvailability = true),
    RTORRENT("rTorrent", false,
        "Piece states are unavailable. Use rTorrent 0.9.8 or 0.16.17 with an open, checked v1 transfer. If progress changed during the read, try again.")
}

@Composable
private fun RemotePieceMapReport(source: PieceSource, transfer: String, ownerCurrent: () -> Boolean, load: suspend () -> ReportedPieceMap?) {
    val includesRequests = source.includesRequests
    val lease by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(false) }
    var observed by remember { mutableStateOf<ReportedPieceMap?>(null) }
    var page by remember { mutableStateOf(0) }
    val target = Modifier.heightIn(min = 48.dp)

    fun check() {
        if (!lease() || busy) return
        opened = true
        busy = true
        observed = null
        page = 0
        scope.launch {
            try {
                val map = withTimeoutOrNull(25_000) { load() }
                if (lease()) observed = map
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                observed = null
            } finally {
                busy = false
            }
        }
    }
    // qBittorrent's answer is checked against the exported private definition, so that read waits for the person.
    val inDetails = startsOpen() && source != PieceSource.QBITTORRENT
    if (inDetails) ReadWhenShown { check() }
    if (!inDetails) OutlinedButton(onClick = { if (opened) { opened = false; observed = null } else check() }, enabled = !busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (opened) "Hide piece states" else "Review piece states…") }
    else PartRead("Piece states", "Refresh piece states", !busy, null) { check() }
    if (opened) {
        val map = observed
        if (map == null) Text(if (busy) "Reading ${source.title} piece states…" else source.unavailable,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        else {
            val from = page * 8
            val shown = map.ranges.drop(from).take(8)
            val title = "${source.title} reported ${map.ranges.sumOf { it.downloaded }} of ${map.pieceCount} " +
                if (includesRequests && !source.includesAvailability) "pieces downloaded." else "verified pieces."
            val lines = shown.map { range ->
                val name = if (range.size == 1) "Piece ${range.start + 1}"
                    else "Pieces ${range.start + 1}–${range.start + range.size}"
                when {
                    source.includesAvailability -> "$name · ${range.downloaded} verified · ${range.inProgress} downloading · " +
                        "${range.availableNotDownloaded} known available · " +
                        "${range.notDownloaded - range.availableNotDownloaded} missing with no known source"
                    includesRequests -> "$name · ${range.downloaded} downloaded · ${range.inProgress} requested or downloading · " +
                        "${range.notDownloaded} not downloaded"
                    else -> "$name · ${range.downloaded} reported verified · ${range.notDownloaded} absent"
                }
            }
            val selectedPage = page
            val clipboard = rememberInformationClipboard(map to selectedPage, sensitive = true) {
                lease() && observed === map && page == selectedPage
            }
            SelectableInformation(clipboard) {
                Column {
                    map.definition?.let { identity ->
                        identity.v1?.let { Text("v1 info hash $it") }
                        Text("v2 info hash ${identity.v2}")
                        Text("The exported definition matches. Piece states are reported by the client.")
                    }
                    Text(title, style = MaterialTheme.typography.bodySmall)
                    lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            val empty = ColourRole.PIECE_MISSING.color
            val downloading = ColourRole.PIECE_REQUESTED.or(ChunksColors.Green)
            val downloaded = ColourRole.PIECE_VERIFIED.or(ChunksColors.PurpleLight)
            val available = ColourRole.PIECE_AVAILABLE.color
            Text(when {
                source.includesAvailability -> "Ranges are in torrent order. Deluge reports checked pieces, downloads in progress, " +
                    "pieces available from known peers and missing pieces. Peer availability can change."
                includesRequests -> "Ranges are in torrent order. Bars show downloaded, requested or downloading, and not downloaded pieces."
                else -> "Ranges are in torrent order. ${source.title} reports present and absent pieces from its stopped job. Peer availability is unknown."
            },
                style = MaterialTheme.typography.bodySmall)
            Text(remotePieceBasis(source.title), style = MaterialTheme.typography.bodySmall)
            Spacer(with(MouldedShapes) { Modifier.fillMaxWidth().gridRoom(shown.size) }.drawWithCache {
                val grid = MouldedShapes.Grid(shown.size, size.width, density)
                val tiles = grid.tiles(transfer)
                onDrawBehind {
                shown.forEachIndexed { index, range ->
                    with(tiles) { drawTile(range.start, grid.at(index), empty, downloaded to range.downloaded.toFloat() / range.size,
                        downloading to range.inProgress.toFloat() / range.size, available to range.availableNotDownloaded.toFloat() / range.size) }
                }
                }
            })
            OutlinedButton(onClick = { clipboard.copy((listOf(title) + lines).joinToString("\n")) },
                modifier = target) { Text("Copy reviewed piece states") }
            if (map.ranges.size > 8) ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { page-- }, enabled = page > 0,
                    modifier = place) { Text("Previous ranges") }
                OutlinedButton(onClick = { page++ }, enabled = from + 8 < map.ranges.size,
                    modifier = place) { Text("Next ranges") }
            }
        }
        if (!inDetails) OutlinedButton(onClick = ::check, enabled = !busy, modifier = target) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh piece states") }
    }
}
