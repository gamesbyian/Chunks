package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.exactValues
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.Checkbox
import io.github.gamesbyian.chunks.RadioButton
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.gamesbyian.chunks.ActionTile
import io.github.gamesbyian.chunks.ChunkedProgressBar
import io.github.gamesbyian.chunks.ChunksBanner
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.ChunksTone
import io.github.gamesbyian.chunks.ExternalIntakeDelivery
import io.github.gamesbyian.chunks.InformationClipboard
import io.github.gamesbyian.chunks.LocalDownloadPlace
import io.github.gamesbyian.chunks.SelectableInformation
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

private class CreateWork {
    val bytes = MutableStateFlow(0L)
    val cancelled = AtomicBoolean()
}

@Composable
private fun CreateWorkProgress(
    work: CreateWork, total: Long, tone: ChunksTone = ChunksTone.ACTIVE, label: (String, String) -> String
) {
    val done by work.bytes.collectAsStateWithLifecycle()
    Text(label(Units.bytes(done), Units.bytes(total)), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    ChunkedProgressBar(done.toFloat() / total.coerceAtLeast(1), Modifier.fillMaxWidth(), tone = tone)
    OutlinedButton(onClick = { work.cancelled.set(true) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("common.cancel", "Cancel"))
    }
}

/**
 * Create & Share, first journey: pick a local file or folder, review what
 * recipients will see, build the .torrent on the local device, then save it, share
 * the magnet or copy it. Nothing is sent anywhere and nothing seeds yet; the
 * result says so.
 */
@Composable
internal fun CreateTorrentScreen(
    onBack: () -> Unit,
    /** Tests start from an already-listed source; the app always starts empty. */
    initialSource: CreateTorrentSource? = null,
    /** A file shared to the "Create torrent" target; listed once, then consumed. */
    shared: ExternalIntakeDelivery.Create? = null,
    onSharedConsumed: () -> Unit = {},
    /** Source itself lives in an Activity-retained RAM owner when supplied. */
    retainedSourceState: androidx.compose.runtime.MutableState<CreateTorrentSource?>? = null,
    isSourceCurrent: () -> Boolean = { true },
    /** Connected clients that could seed the created files from their own server. */
    seedTargets: List<RemoteSeedTarget> = emptyList(),
    /** Read-only preview; actual copying independently validates the Place again. */
    seedCopyReview: (Context, TorrentMetainfoBuilder.Created, TorrentMetainfoBuilder.Request?) -> SeedReview =
        ::reviewSeedCopy
) {
    val context = LocalContext.current
    // Retained entries may outlive an Activity after rotation. File-open
    // closures must capture the application ContentResolver, not that Activity.
    val sourceContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val sourceHolder = retainedSourceState ?: remember { mutableStateOf(initialSource) }
    var source by sourceHolder
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var scanRevision by remember { mutableStateOf(0) }
    var similar by remember(source) { mutableStateOf("") }
    var collectionNames by remember(source) { mutableStateOf("") }
    var nodes by remember(source) { mutableStateOf("") }
    var editNodes by remember(source) { mutableStateOf(false) }
    var showLinks by remember(source) { mutableStateOf(false) }
    var mirrors by remember(source) { mutableStateOf("") }
    var trackers by remember { mutableStateOf("") }
    var private by remember { mutableStateOf(false) }
    var peerRoot by remember(source) { mutableStateOf<PeerCertificateRoot?>(null) }
    var alignFiles by remember(source) { mutableStateOf(false) }
    var format by remember { mutableStateOf(CreationFormat.V1) }
    var created by remember { mutableStateOf<CreatedTorrentReview?>(null) }
    var building by remember { mutableStateOf<CreateWork?>(null) }
    var seedReview by remember { mutableStateOf<SeedReview?>(null) }
    var superSeed by remember { mutableStateOf(false) }
    var seeding by remember { mutableStateOf<CreateSeedCopy.Outcome.Seeding?>(null) }
    var unconfirmed by remember { mutableStateOf<CreateSeedCopy.Outcome.Unconfirmed?>(null) }
    var copying by remember { mutableStateOf<CreateWork?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun retireSourceWork() {
        scanJob?.cancel()
        scanJob = null
        building?.cancelled?.set(true)
        building = null
        // Keep the copying slot until the old worker settles.
        copying?.cancelled?.set(true)
    }

    fun scan(block: suspend () -> CreateTorrentSource, onHandled: () -> Unit = {}) {
        val currentRevision = ++scanRevision
        retireSourceWork()
        source = null
        created = null
        message = null
        val task = scope.launch(start = CoroutineStart.LAZY) {
            // A configuration change cancels this read-only scan. Keep the
            // shared request queued, so the new Activity can read it again.
            // A later explicit source outranks any older scan completion.
            var settled = false
            try {
                val reviewed = block()
                if (scanRevision == currentRevision) source = reviewed
                settled = true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: TorrentMetainfoBuilder.Cancelled) {
                if (scanRevision == currentRevision) message = tr("common.cancelled", "Cancelled.")
                settled = true
            } catch (e: Exception) {
                if (scanRevision == currentRevision)
                    message = e.message ?: tr("create.create_torrent_screen.these_files_could_not_be_read",
                        "These files could not be read.")
                settled = true
            } finally {
                if (scanRevision == currentRevision) scanJob = null
                // Only a completed read/refusal consumes this one-shot source.
                // Lifecycle cancellation may not erase the only retained URI.
                if (settled) onHandled()
            }
        }
        scanJob = task
        task.start()
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scan(block = { CreateTorrentSource.fromDocument(sourceContext, uri) })
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scan(block = { CreateTorrentSource.fromTree(sourceContext, uri) })
    }
    LaunchedEffect(shared) {
        when (val request = shared?.request) {
            is SharedCreateDocument.Request.File -> scan(
                block = { CreateTorrentSource.fromDocument(sourceContext, request.uri) },
                onHandled = onSharedConsumed
            )
            is SharedCreateDocument.Request.Unusable -> {
                ++scanRevision
                retireSourceWork()
                source = null
                created = null
                message = request.reason
                onSharedConsumed()
            }
            null -> return@LaunchedEffect
        }
    }
    val busy = scanJob != null || building != null || copying != null

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(tr("create.create_torrent_screen.make_it_shareable", "Make it shareable."), style = MaterialTheme.typography.headlineSmall)
        Text(tr("create.create_torrent_screen.choose_a_file_or_folder_on_this",
            "Choose a file or folder on this device. Chunks builds a .torrent and a magnet link here, on the local device. Nothing is " +
            "uploaded or published."), style = MaterialTheme.typography.bodyMedium)
        val stack = LocalDensity.current.fontScale >= 1.5f
        if (stack) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionTile(tr("create.create_torrent_screen.choose_a_file", "Choose a file"), ChunksColors.Cyan, { filePicker.launch(arrayOf("*/*")) },
                Modifier.fillMaxWidth(), enabled = !busy, icon = R.drawable.chunks_glyph_file, stacked = false)
            ActionTile(tr("common.choose_a_folder", "Choose a folder"), ChunksColors.Yellow, { folderPicker.launch(null) },
                Modifier.fillMaxWidth(), enabled = !busy, icon = R.drawable.chunks_glyph_folder, stacked = false)
        } else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionTile(tr("create.create_torrent_screen.choose_a_file", "Choose a file"), ChunksColors.Cyan, { filePicker.launch(arrayOf("*/*")) },
                Modifier.weight(1f).fillMaxHeight(), enabled = !busy, icon = R.drawable.chunks_glyph_file)
            ActionTile(tr("common.choose_a_folder", "Choose a folder"), ChunksColors.Yellow, { folderPicker.launch(null) },
                Modifier.weight(1f).fillMaxHeight(), enabled = !busy, icon = R.drawable.chunks_glyph_folder)
        }
        if (scanJob != null) Text(tr("create.create_torrent_screen.reading_the_file_list", "Reading the file list…"), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })

        source?.let { picked ->
            val sourceClipboard = rememberInformationClipboard(picked, sensitive = true) {
                isSourceCurrent() && sourceHolder.value === picked
            }
            CreateReview(picked, sourceClipboard)
            CreatedPaths(picked, !busy) {
                isSourceCurrent() && sourceHolder.value === picked && scanJob == null && building == null && copying == null
            }
            if (created == null) CreationFileReview(picked, !busy) { replacement ->
                if (sourceHolder.value === picked && isSourceCurrent() && building == null &&
                    created == null && copying == null && scanJob == null) {
                    source = replacement
                    seedReview = null
                    message = null
                }
            }
            OutlinedTextField(value = trackers, onValueChange = { trackers = it; created = null },
                label = { Text(tr("create.create_torrent_screen.trackers_optional_one_per_line", "Trackers (optional, one per line)")) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), minLines = 2)
            Text(tr("create.create_torrent_screen.without_trackers_other_bittorrent_apps_can_still",
                "Without trackers, other BitTorrent apps can still find peers through DHT, but some apps and seedboxes need at least " +
                "one tracker."), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(value = private, enabled = !busy, role = Role.Checkbox, onValueChange = { private = it; created = null }),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox("CreateTorrentScreen.1", checked = private, enabled = !busy, onCheckedChange = null)
                Text(tr("create.create_torrent_screen.private_torrent_for_a_private_tracker_no",
                    "Private torrent, for a private tracker (no DHT or peer exchange; no magnet link)"),
                    modifier = Modifier.padding(start = 8.dp))
            }
            PeerCertificateRootSection(peerRoot, !busy) { chosen ->
                // A build in progress keeps the choice it started with.
                if (sourceHolder.value === picked && building == null && copying == null) {
                    peerRoot = chosen
                    created = null
                    seedReview = null
                    message = null
                }
            }
            OutlinedButton(onClick = { editNodes = !editNodes }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (editNodes) tr("common.hide_dht_bootstrap_nodes", "Hide DHT bootstrap nodes") else tr("create.create_torrent_screen.dht_bootstrap_nodes_bep_5",
                    "DHT bootstrap nodes (BEP 5)…"))
            }
            if (editNodes || nodes.isNotBlank()) {
                Text(tr("create.create_torrent_screen.for_a_public_torrent_without_trackers_you",
                    "For a public torrent without trackers, you can include up to eight public IPv4 addresses and UDP ports " +
                    "(1024–65535). Everyone with the .torrent can see and contact them. Use only nodes you may publish. Creating this " +
                    "file does not enable DHT or contact them."),
                    style = MaterialTheme.typography.bodySmall)
                if (nodes.isNotBlank() && (private || trackers.isNotBlank())) {
                    Text(tr("create.create_torrent_screen.clear_the_nodes_or_use_a_public",
                        "Clear the nodes or use a public torrent without trackers."),
                        color = MaterialTheme.colorScheme.error)
                }
                if (editNodes) {
                    OutlinedTextField(nodes, {
                        if (it.length <= 512) { nodes = it; created = null; seedReview = null; message = null }
                    }, label = { Text(tr("common.ipv4_port_one_per_line", "IPv4:port, one per line")) }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth(), minLines = 2,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri, autoCorrectEnabled = false))
                } else {
                    Text(tr("create.create_torrent_screen.dht_nodes_to_include",
                        "DHT nodes to include · {linesCount}",
                        nodes.lines().count { it.isNotBlank() }))
                }
            }
            OutlinedTextField(value = mirrors, onValueChange = {
                if (it.length <= 20 * 2049) {
                    mirrors = it
                    created = null
                    seedReview = null
                    message = null
                }
            }, label = { Text(tr("create.create_torrent_screen.https_web_seeds_optional_one_per_line",
                "HTTPS web seeds (optional, one per line)")) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri, autoCorrectEnabled = false))
            Text(tr("create.create_torrent_screen.everyone_with_the_torrent_can_see_these",
                "Everyone with the .torrent can see these addresses and contact the servers. Use only public links without secrets. " +
                "For a folder, enter the parent address ending in /. Web seeds are unavailable for private torrents."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { showLinks = !showLinks }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (showLinks) tr("create.create_torrent_screen.hide_public_torrent_links", "Hide public torrent links") else tr("create.create_torrent_screen.public_torrent_links_bep_38",
                    "Public torrent links (BEP 38)…"))
            }
            if (showLinks || similar.isNotBlank() || collectionNames.isNotBlank()) {
                Text(tr("create.create_torrent_screen.these_public_links_change_the_info_hash",
                    "These public links change the info hash. Everyone who receives the metadata can see them. Only enter links you " +
                    "may disclose. Your Chunks collections stay separate."),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (showLinks) {
                OutlinedTextField(similar, {
                    if (it.length <= 2048) { similar = it; created = null; seedReview = null; message = null }
                }, label = { Text(tr("create.create_torrent_screen.similar_torrent_v1_hashes_one_per_line",
                    "Similar torrent v1 hashes, one per line")) },
                    enabled = !busy, maxLines = 5, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(collectionNames, {
                    if (it.length <= 4096) { collectionNames = it; created = null; seedReview = null; message = null }
                }, label = { Text(tr("create.create_torrent_screen.public_collection_names_one_per_line",
                    "Public collection names, one per line")) },
                    enabled = !busy, maxLines = 5, modifier = Modifier.fillMaxWidth())
            }
            Text("Torrent format", style = MaterialTheme.typography.titleMedium)
            Column(Modifier.selectableGroup()) {
                CreationFormat.entries.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected = format == option, enabled = !busy, role = Role.RadioButton, onClick = {
                            if (format != option) {
                                format = option
                                created = null
                                seedReview = null
                                message = null
                            }
                        }).testTag(option.tag), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton("CreateTorrentScreen.2", selected = format == option, enabled = !busy, onClick = null)
                        Text(option.label, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
            Text(when (format) {
                CreationFormat.V1 -> tr("create.create_torrent_screen.bittorrent_v1_only_the_widest_compatibility",
                    "BitTorrent v1 only: the widest compatibility.")
                CreationFormat.HYBRID -> tr("create.create_torrent_screen.apps_that_support_v2_use_its_stronger",
                    "Apps that support v2 use its stronger SHA-256 hashes. Older apps still use v1. Files are aligned to piece " +
                    "boundaries, and the torrent has two info hashes.")
                CreationFormat.V2 -> tr("create.create_torrent_screen.only_v2_clients_can_join_this_swarm",
                    "Only v2 clients can join this swarm. Seeding a copy verifies the full SHA-256 info hash.")
            }, style = MaterialTheme.typography.bodySmall)
            val compactLength = if (picked.selectedCount == 1 && format == CreationFormat.V1 &&
                !private && peerRoot == null && similar.isBlank() && collectionNames.isBlank())
                remember(picked) { BrowserSeederExport.compactPieceLength(picked.name, picked.entries) } else null
            var compact by remember(picked, compactLength) { mutableStateOf(false) }
            if (compactLength != null) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(value = compact, enabled = !busy, role = Role.Checkbox, onValueChange = {
                        compact = it
                        created = null
                        seedReview = null
                        message = null
                    }), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("CreateTorrentScreen.3", checked = compact, enabled = !busy, onCheckedChange = null)
                    Text(tr("create.create_torrent_screen.fit_the_browser_peer_code_in_a", "Fit the browser peer code in a QR image"), modifier = Modifier.padding(start = 8.dp))
                }
                Text(tr("create.create_torrent_screen.uses_larger_pieces_and_changes_the_torrent",
                    "Uses larger pieces ({compactLength}) and changes the torrent hash. Choose before sharing. No connection starts.",
                    Units.bytes(compactLength.toLong())), style = MaterialTheme.typography.bodySmall)
            }
            if (picked.selectedCount > 1 && format == CreationFormat.V1) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(value = alignFiles, enabled = !busy, role = Role.Checkbox, onValueChange = {
                        alignFiles = it
                        created = null
                        seedReview = null
                    }), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("CreateTorrentScreen.4", checked = alignFiles, enabled = !busy, onCheckedChange = null)
                    Text(tr("create.create_torrent_screen.align_each_file_to_a_piece_boundary", "Align each file to a piece boundary"), modifier = Modifier.padding(start = 8.dp))
                }
                Text(tr("create.create_torrent_screen.uses_virtual_padding_in_the_v1_torrent",
                    "Uses virtual padding in the v1 torrent for clients that support BEP 47."),
                    style = MaterialTheme.typography.bodySmall)
            }
            val build = building
            if (build != null) {
                CreateWorkProgress(build, picked.totalBytes) { hashed, total ->
                    tr("create.create_torrent_screen.building_of_checked", "Building: {hashed} of {total} checked", hashed, total)
                }
            } else if (created?.source !== picked) ActionTile(tr("create.create_torrent_screen.create_torrent", "Create torrent"), ChunksColors.Green, build@{
                if (sourceHolder.value !== picked || !isSourceCurrent() ||
                    building != null || copying != null || scanJob != null) return@build
                val tiers = trackers.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { listOf(it) }
                message = null; seeding = null; unconfirmed = null; seedReview = null
                val request = TorrentMetainfoBuilder.Request(picked.name, picked.entries, tiers, private,
                    pieceLength = if (compact && compactLength != null) compactLength else 0,
                    alignFiles = alignFiles && format == CreationFormat.V1, hybrid = format == CreationFormat.HYBRID,
                    webSeeds = mirrors.lines().map { it.trim() }.filter { it.isNotEmpty() },
                    similarV1 = similar.lines().map { it.trim() }.filter { it.isNotEmpty() },
                    bootstrapNodes = nodes.lines().map { it.trim() }.filter { it.isNotEmpty() },
                    collectionNames = collectionNames.lines().map { it.trim() }.filter { it.isNotEmpty() },
                    peerRoot = peerRoot)
                val v2Only = format == CreationFormat.V2
                val revision = scanRevision
                val work = CreateWork()
                building = work
                fun currentBuild() = building === work && scanRevision == revision &&
                    sourceHolder.value === picked && isSourceCurrent()
                scope.launch {
                    try {
                        val job = coroutineContext.job
                        val cancelled = { work.cancelled.get() || !job.isActive }
                        val finished = withContext(Dispatchers.IO) {
                            val metainfo = TorrentMetainfoBuilder.buildForShare(
                                request, v2Only,
                                onProgress = { work.bytes.value = it },
                                isCancelled = cancelled)
                            val selection = CreatedFileSelection.prepare(metainfo)
                            if (cancelled()) throw TorrentMetainfoBuilder.Cancelled()
                            CreatedTorrentReview(picked, metainfo, request, selection)
                        }
                        if (currentBuild()) created = finished
                    } catch (failure: kotlinx.coroutines.CancellationException) {
                        throw failure
                    } catch (_: TorrentMetainfoBuilder.Cancelled) {
                        if (currentBuild()) message = tr("create.create_torrent_screen.cancelled_nothing_was_created",
                            "Cancelled. Nothing was created.")
                    } catch (e: Exception) {
                        if (currentBuild()) message = e.message ?: tr("create.create_torrent_screen.the_torrent_could_not_be_created",
                            "The torrent could not be created.")
                    } finally {
                        if (building === work) building = null
                    }
                }
            }, Modifier.fillMaxWidth(), enabled = !busy, icon = R.drawable.chunks_glyph_add_torrent, stacked = false)
        }

        created?.takeIf { it.source === source }?.let { finished ->
            val done = finished.metainfo
            val currentResult = { isSourceCurrent() && created === finished && sourceHolder.value === finished.source }
            val resultClipboard = rememberInformationClipboard(finished, sensitive = true) {
                isSourceCurrent() && created === finished && sourceHolder.value === finished.source
            }
            Text("Torrent created", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            SelectableInformation(resultClipboard) {
                Column {
                    Text(tr("create.create_torrent_screen.pieces_of_bytes_per_piece",
                        "{pieceCount} pieces of {pieceLength} ({pieceLength2} bytes per piece)",
                        done.pieceCount, Units.bytes(done.pieceLength.toLong()), done.pieceLength), style = MaterialTheme.typography.bodySmall)
                    if (done is TorrentMetainfoBuilder.Result) Text(if (done.infoHashV2 == null) tr("create.create_torrent_screen.info_hash",
                        "Info hash {infoHashV1}",
                        done.infoHashV1) else tr("create.create_torrent_screen.v1_info_hash",
                        "v1 info hash {infoHashV1}",
                        done.infoHashV1),
                        style = MaterialTheme.typography.bodySmall)
                    done.infoHashV2?.let { Text(tr("create.create_torrent_screen.v2_info_hash", "v2 info hash {value}", it), style = MaterialTheme.typography.bodySmall) }
                    finished.request.peerRoot?.let { Text(tr("create.create_torrent_screen.peers_need_a_certificate_from",
                        "Peers need a certificate from {subject}",
                        it.subject)) }
                    finished.request.similarV1.forEach { Text(tr("create.create_torrent_screen.similar_torrent",
                        "Similar torrent · {value}",
                        it)) }
                    finished.request.collectionNames.forEach { Text(tr("create.create_torrent_screen.public_collection",
                        "Public collection · {value}",
                        it)) }
                    if (finished.request.bootstrapNodes.isNotEmpty()) {
                        Text(tr("create.create_torrent_screen.public_dht_bootstrap_nodes_in_this_torrent",
                            "Public DHT bootstrap nodes in this .torrent only"))
                        finished.request.bootstrapNodes.forEach { Text(it) }
                        Text(tr("create.create_torrent_screen.the_magnet_omits_these_nodes_other_apps",
                            "The magnet omits these nodes. Other apps may discard them when exporting a new copy."))
                    }
                    if (finished.request.webSeeds.isNotEmpty()) {
                        Text(tr("create.create_torrent_screen.web_seeds_included_in_the_torrent_only",
                            "Web seeds included in the .torrent only · {webSeedsCount}",
                            finished.request.webSeeds.size))
                        finished.request.webSeeds.forEach { Text(it) }
                        Text(tr("create.create_torrent_screen.server_availability_and_file_contents_have_not",
                            "Server availability and file contents have not been checked."))
                    }
                    if (done.paddingBytes > 0) Text(tr("create.create_torrent_screen.virtual_padding_bytes",
                        "{paddingBytes} virtual padding bytes",
                        done.paddingBytes),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            if (done is TorrentMetainfoBuilder.Result) OutlinedButton(onClick = { resultClipboard.copy(done.infoHashV1) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (done.infoHashV2 == null) tr("create.create_torrent_screen.copy_created_info_hash", "Copy created info hash") else tr("create.create_torrent_screen.copy_v1_info_hash",
                    "Copy v1 info hash"))
            }
            done.infoHashV2?.let { v2 ->
                OutlinedButton(onClick = { resultClipboard.copy(v2) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("create.create_torrent_screen.copy_v2_info_hash",
                        "Copy v2 info hash")) }
            }
            val seeded = seeding
            val pendingCheck = unconfirmed
            if (pendingCheck != null) {
                ChunksBanner(tr("create.create_torrent_screen.seeding_status_unknown", "Seeding status unknown"),
                    tr("create.create_torrent_screen.the_transfer_may_already_be_running_check",
                        "The transfer may already be running. Check On this device before trying again. Review the copy at {path}.",
                        pendingCheck.copy.path), ChunksTone.ERROR)
            } else if (seeded != null) {
                ChunksBanner(tr("create.create_torrent_screen.verified_a_copy_on_this_device", "Verified a copy on this device"),
                    tr("create.create_torrent_screen.at_creation_chunks_verified_every_piece_at",
                        "At creation, Chunks verified every piece at {path} and started seeding. Manage this copy from On this " +
                        "device.{superSeeding}",
                        seeded.copy.path, (seeded.superSeeding?.let { " " + createdSuperSeedingNote(it) } ?: "")), ChunksTone.COMPLETE)
                if (finished.request.peerRoot != null) ChunksBanner(tr("create.create_torrent_screen.this_device_needs_its_certificate",
                    "This device needs its certificate"),
                    tr("create.create_torrent_screen.no_peer_can_connect_until_this_copy",
                        "No peer can connect until this copy has one. Open it from On this device and choose SSL torrent certificate."),
                    ChunksTone.PAUSED)
                CreatedSeedStatus(seeded, currentResult)
            } else {
                ChunksBanner(tr("create.create_torrent_screen.not_seeding_yet", "Not seeding yet"),
                    tr("create.create_torrent_screen.nobody_can_download_these_files_until_a",
                        "Nobody can download these files until a BitTorrent app that has them is running and reachable."),
                    ChunksTone.PAUSED)
                val copied = copying
                val review = seedReview
                when {
                    copied != null -> {
                        CreateWorkProgress(copied, done.totalBytes, ChunksTone.COMPLETE) { copiedBytes, total ->
                            tr("create.create_torrent_screen.copying_and_checking_of",
                                "Copying and checking: {copiedBytes} of {total}",
                                copiedBytes, total)
                        }
                    }
                    review != null -> {
                        Text(review.summary, style = MaterialTheme.typography.bodyMedium)
                        review.warning?.let { ChunksBanner(tr("create.create_torrent_screen.peers_may_not_find_this_device",
                            "Peers may not find this device"), it, ChunksTone.ERROR) }
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(value = superSeed, role = Role.Checkbox, onValueChange = { superSeed = it }),
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox("CreateTorrentScreen.5", checked = superSeed, onCheckedChange = null)
                            Text(tr("create.create_torrent_screen.start_as_a_super_seed_offer_each",
                                "Start as a super-seed: offer each peer one piece at a time to spread a new torrent with less upload. " +
                                "Slower with few peers; some private trackers do not allow it."),
                                modifier = Modifier.padding(start = 8.dp))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ActionTile(tr("create.create_torrent_screen.copy_and_seed", "Copy and seed"), ChunksColors.Green, {
                                if (!currentResult() || copying != null || seedReview !== review) return@ActionTile
                                val request = finished.request
                                val asSuperSeed = superSeed
                                val work = CreateWork()
                                seedReview = null; copying = work; message = null
                                scope.launch {
                                    try {
                                        val job = coroutineContext.job
                                        val outcome = withContext(Dispatchers.IO) {
                                            seedCopyOnLocal(context, request, done, review, asSuperSeed,
                                                onProgress = { work.bytes.value = it }) {
                                                work.cancelled.get() || !job.isActive
                                            }
                                        }
                                        if (!currentResult()) return@launch
                                        when (outcome) {
                                            is CreateSeedCopy.Outcome.Seeding -> seeding = outcome
                                            is CreateSeedCopy.Outcome.Unconfirmed -> unconfirmed = outcome
                                            is CreateSeedCopy.Outcome.Refused -> message = outcome.reason
                                        }
                                    } finally {
                                        if (copying === work) copying = null
                                    }
                                }
                            }, Modifier.weight(1f), enabled = review.place != null, stacked = false)
                            OutlinedButton(onClick = { seedReview = null },
                                modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text(tr("common.not_now", "Not now")) }
                        }
                    }
                    else -> ActionTile(tr("create.create_torrent_screen.seed_a_copy_on_this_device", "Seed a copy on this device"), ChunksColors.Green, {
                        if (!currentResult() || copying != null) return@ActionTile
                        scope.launch {
                            val checked = withContext(Dispatchers.IO) { seedCopyReview(context, done, finished.request) }
                            if (currentResult() && copying == null && seeding == null && unconfirmed == null && seedReview == null)
                                seedReview = checked
                        }
                    }, Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_phone, stacked = false)
                }
            }
            // Chunks cannot give another client its peer certificate, so a job there could never seed.
            if (finished.request.peerRoot == null) RemoteCreateSeedPanel(done, finished.request, seedTargets, currentResult)
            CreatedShareActions(finished, currentResult, resultClipboard) { active ->
                scope.launch {
                    try {
                        if (!active()) return@launch
                        val hash = if (done is TorrentMetainfoBuilder.Result) done.infoHashV1
                            else requireNotNull(done.infoHashV2)
                        OwnedDiagnosticShare.shareReviewed(context, "chunks-created-$hash.torrent", done.torrent,
                            "application/x-bittorrent", tr("common.torrent_file", ".torrent file"), active)
                        message = tr("create.create_torrent_screen.a_new_read_only_torrent_is_ready",
                            "A new read-only .torrent is ready to share or save. The receiving app controls where it goes. No torrent " +
                            "was added or started.")
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        if (active()) message = tr("create.create_torrent_screen.could_not_prepare_torrent_sharing_existing_documents",
                            "Could not prepare .torrent sharing: {failureMessage}. Existing documents were left unchanged.",
                            (failure.message ?: tr("common.private_export_unavailable", "Private export unavailable")))
                    }
                }
            }
            if (done.magnet != null) {
                finished.selection?.let { choices ->
                    SelectiveMagnetPicker(choices) { resultClipboard.copy(it) }
                }
            }
            val trackerOptions: (@Composable () -> Unit)? =
                if (seeded != null && done is TorrentMetainfoBuilder.Result && done.infoHashV2 == null &&
                    seeded.identity.v1 == done.infoHashV1 && done.magnet != null) {
                    {
                        androidx.compose.runtime.key(finished, seeded.registration.nativeReviewToken) {
                            LanSeedTrackerPanel(seeded, currentResult)
                        }
                    }
                } else null
            PublicShareManifestPanel(done, finished.request, trackerOptions, currentResult)
        }
        TrackerHistory(null, isSourceCurrent)
        SavedPublicSharesPanel(isSourceCurrent)
        message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
    }
}

private enum class CreationFormat(private val labelMessage: Message, val tag: String) {
    V1(message("create.create_torrent_screen.bittorrent_v1", "BitTorrent v1"), ChunksSemantics.CREATE_V1),
    HYBRID(message("create.create_torrent_screen.bittorrent_v1_v2_hybrid", "BitTorrent v1 + v2 (hybrid)"), ChunksSemantics.CREATE_HYBRID),
    V2(message("create.create_torrent_screen.bittorrent_v2_only", "BitTorrent v2 only"), ChunksSemantics.CREATE_V2_ONLY);
    val label: String get() = labelMessage.text
}

private class CreatedTorrentReview(
    val source: CreateTorrentSource,
    val metainfo: TorrentMetainfoBuilder.Created,
    val request: TorrentMetainfoBuilder.Request,
    val selection: CreatedFileSelection?
)

@Composable
private fun CreateReview(source: CreateTorrentSource, clipboard: InformationClipboard) {
    val preview = remember(source) { source.includedEntries(5) }
    SelectableInformation(clipboard) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(source.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(tr("create.create_torrent_screen.file_bytes",
                "{selectedCount} file{selectedCount, plural, one {} other {s}} · {totalBytes} ({totalBytes2} bytes)",
                source.selectedCount, Units.bytes(source.totalBytes), source.totalBytes))
            preview.forEach {
                Text(it.path.joinToString("/") + " · " + Units.bytes(it.sizeBytes),
                    modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), it.sizeBytes) },
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            }
            if (source.selectedCount > 5) Text(tr("create.create_torrent_screen.and_more",
                "and {selectedCount} more",
                source.selectedCount - 5), style = MaterialTheme.typography.bodySmall,
                color = ChunksColors.TextSecondary)
        }
    }
    ChunksBanner(tr("create.create_torrent_screen.what_recipients_will_see", "What recipients will see"),
        tr("create.create_torrent_screen.anyone_with_this_torrent_sees_the_name",
            "Anyone with this torrent sees the name, every file and folder name, and their sizes. Once shared, a torrent cannot be " +
            "taken back. Seeding later will show your IP address to peers."), ChunksTone.PAUSED)
}

/** What "Seed a copy on this device" will do, shown before anything is copied. */
internal class SeedReview(val summary: String, val warning: String?, val place: LocalDownloadPlace? = null) {
    fun confirms(selected: LocalDownloadPlace?): Boolean = place != null && selected != null &&
        selected.kind == place.kind && selected.root == place.root
}

internal fun reviewSeedCopy(
    context: Context, result: TorrentMetainfoBuilder.Created, request: TorrentMetainfoBuilder.Request?
): SeedReview {
    val place = io.github.gamesbyian.chunks.LocalDownloadPlaces.resolveSelected(context)
        ?: return makeSeedCopyReview(result, request, null, 0L, dhtOff = false)
    val free = place.root.let { if (it.exists()) it else it.parentFile }?.usableSpace ?: 0L
    val preview = makeSeedCopyReview(result, request, place.title, free,
        dhtOff = !io.github.gamesbyian.chunks.LocalEngineHolder.dhtPreferred(context))
    return SeedReview(preview.summary + "\n" + place.root.absolutePath, preview.warning, place)
}

/** Pure preview wording, separately testable from Android descriptor/storage capability. */
internal fun makeSeedCopyReview(
    result: TorrentMetainfoBuilder.Created, request: TorrentMetainfoBuilder.Request?,
    destinationTitle: String?, free: Long, dhtOff: Boolean
): SeedReview {
    if (destinationTitle == null) return SeedReview(
        tr("create.create_torrent_screen.no_verified_download_folder_is_available_on",
            "No verified download folder is available on this device, so Chunks cannot seed a copy."), null)
    val trackerless = request?.trackerTiers.isNullOrEmpty()
    return SeedReview(
        tr("create.create_torrent_screen.chunks_copies_into_a_new_folder_in",
            "Chunks copies {totalBytes} into a new folder in {destinationTitle} and seeds that copy. Your original files are not " +
            "moved or changed. {free} is free there.",
            Units.bytes(result.totalBytes), destinationTitle, Units.bytes(free)),
        when {
            request?.private == true && trackerless -> tr("create.create_torrent_screen.this_private_torrent_has_no_tracker_so",
                "This private torrent has no tracker, so no peer can find it.")
            trackerless && dhtOff -> tr("create.create_torrent_screen.this_torrent_has_no_tracker_and_dht",
                "This torrent has no tracker and DHT is off in local settings, so other apps cannot find this device. Add a tracker, " +
                "or turn on DHT under On this device.")
            else -> null
        })
}

/** Android side of [CreateSeedCopy]: verified Place, the shared engine, and its foreground service. */
internal fun seedCopyOnLocal(
    context: Context, request: TorrentMetainfoBuilder.Request, result: TorrentMetainfoBuilder.Created,
    review: SeedReview, superSeed: Boolean, onProgress: (Long) -> Unit, isCancelled: () -> Boolean
): CreateSeedCopy.Outcome {
    val place = io.github.gamesbyian.chunks.LocalDownloadPlaces.resolveSelected(context)
        ?: return CreateSeedCopy.Outcome.Refused(tr("create.create_torrent_screen.no_verified_download_folder_is_available_on_2",
            "No verified download folder is available on this device."))
    if (!review.confirms(place))
        return CreateSeedCopy.Outcome.Refused(tr("create.create_torrent_screen.the_destination_changed_review_the_folder_again",
            "The destination changed. Review the folder again. Nothing was copied."))
    val root = io.github.gamesbyian.chunks.LocalDownloadPlaces.materialize(place)
        ?: return CreateSeedCopy.Outcome.Refused(tr("create.create_torrent_screen.could_not_be_prepared_for_writing_nothing",
            "{placeTitle} could not be prepared for writing. Nothing was copied.",
            place.title))
    val engine = try { io.github.gamesbyian.chunks.LocalEngineHolder.get(context, requireSpeedReadback = true) }
        catch (_: Exception) { return CreateSeedCopy.Outcome.Refused(tr("create.create_torrent_screen.the_local_engine_could_not_start_nothing",
            "The local engine could not start. Nothing was copied.")) }
    val outcome = CreateSeedCopy.copyVerifyAndSeed(request, result, root, engine, onProgress, isCancelled,
        superSeed = superSeed)
    if (outcome is CreateSeedCopy.Outcome.Seeding) {
        try { io.github.gamesbyian.chunks.LocalEngineService.start(context) } catch (_: Exception) { }
    }
    return outcome
}

/** The O215 initial-seeding result after a verified seed copy; ordinary seeding continues either way. */
internal fun createdSuperSeedingNote(outcome: io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome): String =
    when (outcome) {
        io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.APPLIED -> tr("common.super_seeding_is_on_and_saved",
            "Super-seeding is on and saved.")
        io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.APPLIED_NOT_SAVED ->
            tr("create.create_torrent_screen.super_seeding_is_on_but_saving_it",
                "Super-seeding is on, but saving it could not be confirmed; it may not be kept after a restart.")
        else -> tr("create.create_torrent_screen.super_seeding_was_not_confirmed_check_its",
            "Super-seeding was not confirmed. Check its status in Details before trying again.")
    }

internal fun fileName(name: String?): String =
    (name ?: tr("create.create_torrent_screen.shared", "shared")).replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(120) + ".torrent"


@Composable
private fun SelectiveMagnetPicker(result: CreatedFileSelection, copy: (String) -> Unit) {
    var expanded by remember(result) { mutableStateOf(false) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = { expanded = !expanded }, modifier = button) {
        Text(if (expanded) tr("create.create_torrent_screen.discard_file_selection", "Discard file selection") else tr("create.create_torrent_screen.choose_files_for_a_magnet_link",
            "Choose files for a magnet link…"))
    }
    if (!expanded) return
    var selected by remember(result) { mutableStateOf(emptySet<Int>()) }
    var start by remember(result) { mutableStateOf(0) }
    val files = result.choices
    val end = minOf(start + 12, files.size)
    Text(tr("create.create_torrent_screen.select_some_files_for_a_bep_53",
        "Select some files for a BEP 53 link. Anyone with it can discover the whole torrent. Some apps ignore the selection and " +
        "download everything. The link omits trackers and may need DHT to find peers."))
    Text(tr("create.create_torrent_screen.files_of_selected",
        "Files {start}–{end} of {filesCount} · {selectedCount} selected",
        start + 1, end, files.size, selected.size),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    files.subList(start, end).forEach { file ->
        val checked = file.index in selected
        Row(button.toggleable(value = checked, role = Role.Checkbox, onValueChange = {
            selected = if (it) selected + file.index else selected - file.index
        }), verticalAlignment = Alignment.CenterVertically) {
            Checkbox("CreateTorrentScreen.6", checked = checked, onCheckedChange = null)
            Text("#${file.index} · ${file.path} · ${Units.bytes(file.bytes)}", Modifier.padding(start = 8.dp).exactValues { bytes(tr("common.size",
                "Size"), file.bytes) })
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (start > 0) OutlinedButton(onClick = { start -= 12 }, modifier = place) { Text(tr("common.previous_files", "Previous files")) }
        if (end < files.size) OutlinedButton(onClick = { start = end }, modifier = place) { Text(tr("common.next_files", "Next files")) }
    }
    val link = remember(result, selected) { result.selectiveMagnet(selected) }
    if (link != null) Text(tr("create.create_torrent_screen.selected_file_numbers",
        "Selected file numbers · {substringAfter}",
        link.substringAfter("&so=")))
    if (selected.size == files.size) Text(tr("create.create_torrent_screen.for_all_files_use_copy_magnet_link",
        "For all files, use Copy magnet link above."))
    OutlinedButton(onClick = { link?.let(copy) },
        enabled = link != null, modifier = button) { Text(tr("create.create_torrent_screen.copy_selective_magnet_link",
            "Copy selective magnet link")) }
}

private enum class CreatedExport { FILE, SHARE, COPY }

@Composable
private fun CreatedShareActions(finished: CreatedTorrentReview, current: () -> Boolean,
                                clipboard: InformationClipboard, file: (() -> Boolean) -> Unit) {
    val context = LocalContext.current
    val request = finished.request
    val magnet = finished.metainfo.magnet
    val trackers = request.trackerTiers.flatten().distinct()
    var pending by remember(finished) { mutableStateOf<CreatedExport?>(null) }
    var lease by remember(finished) { mutableStateOf<Any?>(null) }
    androidx.lifecycle.compose.LifecycleResumeEffect(finished) {
        lease = Any()
        onPauseOrDispose { lease = null; pending = null }
    }
    fun send(action: CreatedExport, omit: Boolean = false) {
        pending = null
        val ticket = lease ?: return
        fun active() = lease === ticket && current()
        if (!active()) return
        if (action == CreatedExport.FILE) {
            file(::active)
            return
        }
        val link = magnet ?: return
        // The builder appends only tr fields after its encoded name and size.
        val value = if (omit) link.substringBefore("&tr=") else link
        if (action == CreatedExport.COPY) clipboard.copy(value)
        else context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND)
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT, value), tr("common.share_magnet_link", "Share magnet link")))
    }
    fun review(action: CreatedExport) {
        if (lease == null || !current()) return
        if (trackers.isNotEmpty() || request.private ||
            (action == CreatedExport.FILE && request.webSeeds.isNotEmpty())) pending = action
        else send(action)
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ActionTile(tr("create.create_torrent_screen.share_or_save_torrent_file", "Share or save .torrent file"), ChunksColors.Blue, { review(CreatedExport.FILE) },
        Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_file, stacked = false)
    if (magnet != null) {
        ActionTile(tr("common.share_magnet_link", "Share magnet link"), ChunksColors.Purple, { review(CreatedExport.SHARE) },
            Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_magnet, stacked = false)
        OutlinedButton({ review(CreatedExport.COPY) }, button) { Text(tr("common.copy_magnet_link", "Copy magnet link")) }
    }
    val action = pending ?: return
    val verb = if (action == CreatedExport.COPY) tr("common.copy", "Copy") else tr("common.share", "Share")
    ReviewableAlertDialog(onDismissRequest = { pending = null },
        title = { Text(if (action == CreatedExport.FILE) tr("create.create_torrent_screen.review_torrent_disclosure",
            "Review .torrent disclosure") else tr("create.create_torrent_screen.review_magnet_disclosure",
            "Review magnet disclosure")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (request.private) Text(tr("create.create_torrent_screen.this_private_torrent_may_be_restricted_to",
                    "This private torrent may be restricted to your account. Check the tracker’s sharing rules."))
                if (trackers.isNotEmpty()) {
                    Text(tr("create.create_torrent_screen.full_tracker_addresses_can_include_a_personal",
                        "Full tracker addresses can include a personal passkey. Anyone who receives it may use your account."))
                    trackers.forEach { Text(java.net.URI(it).host) }
                }
                if (action == CreatedExport.FILE && request.webSeeds.isNotEmpty())
                    Text(tr("create.create_torrent_screen.the_file_includes_full_web_seed_addresses",
                        "The file includes {webSeedsCount} full web seed addresses. Recipients can contact those servers.",
                        request.webSeeds.size))
                if (action != CreatedExport.FILE) {
                    Text(tr("create.create_torrent_screen.without_trackers_the_link_keeps_the_name",
                        "Without trackers the link keeps the name, size and exact topic. Peer discovery may be limited."))
                    OutlinedButton({ if (pending == action) send(action, omit = true) }, button) {
                        Text(tr("create.create_torrent_screen.without_trackers", "{verb} without trackers", verb))
                    }
                }
            }
        }, confirmButton = {
            OutlinedButton({ if (pending == action) send(action) }, button) {
                Text(if (action == CreatedExport.FILE) tr("create.create_torrent_screen.share_or_save_reviewed_file",
                    "Share or save reviewed file") else tr("create.create_torrent_screen.with_trackers",
                    "{verb} with trackers",
                    verb))
            }
        }, dismissButton = {
            OutlinedButton({ pending = null }) { Text(tr("common.cancel", "Cancel")) }
        })
}
