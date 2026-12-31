package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientRename
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.receiptHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Peers, trackers, web seeds and file names of a v2 or hybrid qBittorrent job: the same panels a v1 job gets. */
@Composable
internal fun ReportedTransferDetails(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity, copyOwner: DetailCopyOwner?,
    ownerCurrent: () -> Boolean,
    submit: (ProtocolOperationKind, suspend () -> ClientOperationOutcome) -> Unit, writable: Boolean, fileCheck: ClientFileCheckState?
) {
    val create = profile.operations ?: return
    val view = remember(profile.identityWitness, registration) {
        (create().client as? QBittorrentClient)?.takeIf { it.ownsProfile(profile.id) }
            ?.let { QBittorrentRegisteredView(it, registration) }
    } ?: return
    val hash = registration.locator
    val current = ownerCurrent()
    InSection(DetailsSection.PEERS) {
        RemotePeerChecks(hash, profile.label, current, view, copyOwner)
        RemoteDetailsPeers(hash, profile.label, current, view) { TimedSwitchTarget.saved(it, profile.id) }
        RemoteTrackerStatusCheck(hash, profile.label, current, view, copyOwner)
        RemoteDetailsSources(hash, profile.label, profile.id, current, view, ownerCurrent)
    }
    if (current && writable) {
        val inDetails = startsOpen()
        val check = { submit(ProtocolOperationKind.QBITTORRENT_RECOVERY) {
            view.checkFiles().also { fileCheck?.settled(ProtocolOperationKind.QBITTORRENT_RECOVERY, it) } } }
        DashboardAction(DetailsAction.RECHECK, Modifier.heightIn(min = 48.dp)) { cell ->
            if (inDetails) ActionTile(tr("common.recheck", "Recheck"), ChunksColors.Yellow, onClick = check,
                modifier = cell.semantics { contentDescription = tr("reported_transfer_details.check_downloaded_files",
                    "Check downloaded files") },
                icon = R.drawable.chunks_glyph_refresh, compact = true)
            else OutlinedButton(onClick = check, modifier = cell) { Text(tr("reported_transfer_details.check_downloaded_files",
                "Check downloaded files")) }
        }
        InSection(DetailsSection.SPEED) {
            for (firstLast in listOf(false, true)) QBitSequenceControl(view::reviewSequence, ownerCurrent,
                { _, _, change -> submit(ProtocolOperationKind.QBITTORRENT_PIECE_ORDER, change) }, firstLast)
        }
    }
    var relocating by remember(view) { mutableStateOf(false) }
    if (current && (writable || relocating)) InSection(DetailsSection.STORAGE) {
        if (writable) OutlinedButton(onClick = { relocating = !relocating }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (relocating) tr("common.cancel_folder_change", "Cancel folder change") else tr("reported_transfer_details.move_files_to_another_folder",
                "Move files to another folder…"))
        }
        if (relocating) ChangeFolderForm(view, hash, profile.label, writable, writable) { directory, _ ->
            relocating = false
            submit(ProtocolOperationKind.QBITTORRENT_MOVE) {
                view.moveFiles(directory).also { fileCheck?.settled(ProtocolOperationKind.QBITTORRENT_MOVE, it) } }
        }
    }
    InSection(DetailsSection.FILES) { ReportedFileNames(view, profile.label, profile.id, current && writable, copyOwner) { files, changes ->
        submit(ProtocolOperationKind.QBITTORRENT_RENAME) {
            view.renameFiles(files, changes).also {
                if (it is ClientOperationOutcome.Verified)
                    RemoteRenameUndo.confirmed(profile.id, registration.receiptHash, changes)
            }
        }
    } }
}

/** Reads the names only when asked, then hands exact changes on. Sends nothing itself. */
@Composable
private fun ReportedFileNames(
    view: QBittorrentRegisteredView, clientLabel: String, profileId: String, enabled: Boolean, copyOwner: DetailCopyOwner?,
    onRename: (List<ClientFile>, List<ClientRename>) -> Unit
) {
    val scope = rememberCoroutineScope()
    var files by remember(view) { mutableStateOf<List<ClientFile>?>(null) }
    var reading by remember(view) { mutableStateOf(false) }
    var failed by remember(view) { mutableStateOf(false) }
    val shown = files
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (shown == null) OutlinedButton(enabled = enabled && !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            reading = true
            failed = false
            scope.launch {
                try {
                    files = withContext(Dispatchers.IO) { view.files(view.registration.locator) }
                } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { failed = true }
                finally { reading = false }
            }
        }) { Text(if (reading) tr("reported_transfer_details.reading_files", "Reading files…") else tr("reported_transfer_details.read_files", "Read files")) }
        else ReportedFileMenu(view, shown, clientLabel, profileId, enabled, copyOwner)
        if (shown != null) RemoteFileRenameEditor(view, shown, clientLabel, enabled,
            RemoteRenameUndo.offer(profileId, view.registration.receiptHash, shown)) { changes ->
            files = null
            onRename(shown, changes)
        }
        if (failed) Text(tr("reported_transfer_details.the_file_names_could_not_be_read",
            "The file names could not be read from {clientLabel}.",
            clientLabel),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/** The files just read, each with the ordinary file menu. */
@Composable
private fun ReportedFileMenu(view: QBittorrentRegisteredView, files: List<ClientFile>, clientLabel: String, profileId: String,
                             current: Boolean, copyOwner: DetailCopyOwner?) {
    var requested by remember(files) { mutableStateOf(0) }
    val page = FilePages.selectLoaded(files.size, requested)
    RemoteFileActions(profileId, clientLabel, view.registration.locator, view, current, copyOwner, registered = view.registration.identity,
        transfer = { view.torrent(it) }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteFilePagerControls(page, files.size, { requested = page.number - 1 }, { requested = page.number + 1 })
            files.subList(page.firstIndex, page.endExclusive).forEach { file ->
                androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    FileTypeMark(file.path)
                    Text(file.path, Modifier.weight(1f))
                    FileActionsButton(ListedFile(file.index, file.path, file.sizeBytes, file.completedBytes))
                }
            }
        }
    }
}
