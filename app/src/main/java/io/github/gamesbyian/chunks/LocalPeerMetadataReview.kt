package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.engine.LocalPeerDefinition
import io.github.gamesbyian.chunks.engine.LocalPeerLayers
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A cancellable review alongside the existing picker. Never submits an Add. */
@Composable
private fun MetadataTrackerChoice(request: LocalPeerDefinition, enabled: Boolean,
                                  choice: Int?, choose: (Int?) -> Unit) {
    if (request.trackerHosts.isEmpty()) return
    Text("For this lookup only, you can use one tracker with DHT, local discovery and peer exchange off. " +
        "Add still includes all listed trackers.")
    request.trackerHosts.forEachIndexed { index, host ->
        OutlinedButton(enabled = enabled && choice != index, onClick = { choose(index) }) {
            Text(if (choice == index) "Selected · ${index + 1} · $host" else "Use only ${index + 1} · $host")
        }
    }
    if (choice != null) OutlinedButton(enabled = enabled, onClick = { choose(null) }) {
        Text("Use all tracker tiers and enabled discovery")
    }
}

@Composable
internal fun LocalPeerMetadataReview(
    request: LocalPeerDefinition, enabled: Boolean, dht: Boolean,
    begin: suspend () -> Job, finish: (Job) -> Unit,
    onReview: (Job, PendingLocalAdd?) -> Unit
) {
    // An ordinary magnet needs no review, so it stays one line until asked for.
    var open by remember(request) { mutableStateOf(!request.v1Only) }
    if (open) PeerMetadataReview(request, enabled, dht, begin, finish, onReview)
    else OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("See this magnet's files before adding…")
    }
}

@Composable
private fun PeerMetadataReview(
    request: LocalPeerDefinition, enabled: Boolean, dht: Boolean,
    begin: suspend () -> Job, finish: (Job) -> Unit,
    onReview: (Job, PendingLocalAdd?) -> Unit
) {
    val app = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var lookup by remember(request) { mutableStateOf<Job?>(null) }
    DisposableEffect(request, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) lookup?.cancel()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            lookup?.cancel()
        }
    }
    var choosing by remember(request) { mutableStateOf(false) }
    var choosingPayload by remember(request) { mutableStateOf(false) }
    var source by remember(request) { mutableStateOf<List<Uri>?>(null) }
    var problem by remember(request) { mutableStateOf("") }
    // Only a v2 definition can lack piece layers that matching files could rebuild.
    val donorEngine = LocalEngineHolder.current().takeUnless { request.v1Only }
    var offline by remember(request) {
        mutableStateOf<Pair<io.github.gamesbyian.chunks.engine.LocalTorrentEngine, List<LocalStoppedSwarmReview.Sample>>?>(null)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!choosing) return@rememberLauncherForActivityResult
        choosing = false
        val donors = offline
        offline = null
        if (uri == null || !enabled || lookup != null) return@rememberLauncherForActivityResult
        val documents = source
        lookup = scope.launch(start = CoroutineStart.LAZY) {
            val read = begin()
            try {
                val reviewed = withContext(Dispatchers.IO) {
                    try {
                        val selected = SharedTorrentDocument.readPickedCandidate(app.contentResolver, uri)
                        val copies = if (documents == null) null else
                            app.contentResolver.readLayerCopies(documents, donors?.second.orEmpty()) ?: return@withContext null
                        if (!read.isActive) return@withContext null
                        val definition = if (donors == null) request.matchDocument(selected, copies?.map { io.github.gamesbyian.chunks.engine.PieceBytes.Memory(it) })
                        else LocalStoppedSwarmReview.documentLayers(donors.first, request, selected,
                            donors.second, copies.orEmpty()) {
                            read.isActive && LocalEngineHolder.current() === donors.first
                        }
                        definition?.let { request.prepareDraft(it) }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null }
                }
                if (read.isActive) {
                    if (reviewed == null) problem = "Could not verify the public definition, piece layers or requested file numbers. The magnet is unchanged."
                    else onReview(read, reviewed)
                }
            } finally {
                finish(read)
                lookup = null
            }
        }
        lookup?.start()
    }
    val payloadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!choosingPayload) return@rememberLauncherForActivityResult
        choosingPayload = false
        if (uris.isEmpty() || !enabled || lookup != null) return@rememberLauncherForActivityResult
        val combined = addLayerDocuments(source.orEmpty(), uris)
        if (combined == null) problem = "Choose up to 32 distinct documents. Your previous selection is unchanged."
        else source = combined
    }
    var findingDonors by remember(request) { mutableStateOf(false) }
    fun canChoose() = enabled && !findingDonors && !choosing && !choosingPayload && lookup == null
    var tracker by remember(request) { mutableStateOf<Int?>(null) }
    val canDiscover = request.trackerHosts.isNotEmpty() || dht || request.namedPeers.isNotEmpty()
    val discovery = when {
        request.trackerHosts.isNotEmpty() -> "Tracker tiers · " + request.trackerHosts.joinToString(" → ")
        dht -> "Find peers using DHT."
        request.namedPeers.isNotEmpty() -> "No tracker or DHT."
        else -> "No tracker. Enable DHT in Local options to find peers."
    }
    if (!request.v1Only) request.requiredV1?.let { v1 ->
        Text("Optional hybrid review · v1 $v1\nPeer lookup uses v2 only. Both hashes must match before review.")
    }
    request.selected?.let {
        Text("This magnet proposes ${it.size} files by native index. Check and edit the selection after metadata review. Missing or padding indices prevent review.")
    }
    Text("Public ${if (request.v1Only) "v1" else "v2"} metadata · ${request.digest}\n$discovery")
    if (request.namedPeers.isNotEmpty()) Text("This magnet names these peers, which are asked too, now and after Add: " +
        request.namedPeers.joinToString(" · ") { namedPeerText(it) })
    if (request.mirrorHosts.isNotEmpty()) {
        Text("Web seeds · " + request.mirrorHosts.joinToString(" · "))
        Text("These servers can see your IP address and file requests after Start. Metadata review does not contact them.")
    }
    Text("Peers, trackers and enabled discovery services can see your network address and the requested torrent. " +
        "This checks metadata and piece hashes for up to ${request.lookupSeconds} seconds without adding a transfer or downloading files. " +
        if (request.v1Only) "You can still add the magnet as it is." else "If piece layers are missing, choose a .torrent or check matching files.")
    MetadataTrackerChoice(request, canChoose(), tracker) { tracker = it }
    val touch = Modifier.heightIn(min = 48.dp)
    Text("To check offline, choose a matching public .torrent. Only trackers and web seeds listed in this magnet are kept. " +
        "The file’s trackers and web seeds are ignored. The original is kept.")
    if (problem.isNotEmpty()) Text(problem)
    fun chooseDefinition(choices: List<LocalStoppedSwarmReview.Sample>? = null) {
        if (!canChoose()) return
        offline = if (choices == null) null else (donorEngine ?: return) to choices.toList()
        problem = ""
        choosing = true
        try {
            picker.launch(arrayOf("*/*"))
        } catch (_: android.content.ActivityNotFoundException) {
            choosing = false
            offline = null
            problem = "No document picker is available."
        }
    }
    OutlinedButton(enabled = canChoose(), modifier = touch, onClick = { chooseDefinition() }) {
        Text(if (source == null) "Check a .torrent against this magnet"
            else "Rebuild a .torrent offline with ${source.orEmpty().size} selected files")
    }
    if (!request.v1Only && source.orEmpty().size < LocalPeerLayers.MAX_COPIES) {
        Text("To rebuild missing piece layers, select a copy of each file larger than one piece (up to 32 files, 8 MiB total). " +
            "Chunks reads each copy once, keeps it with its provider and never sends its contents to peers or downloads into it.")
        OutlinedButton(enabled = canChoose(), modifier = touch, onClick = {
            if (canChoose()) {
                problem = ""
                choosingPayload = true
                try {
                    payloadPicker.launch(arrayOf("*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    choosingPayload = false
                    problem = "No document picker is available."
                }
            }
        }) { Text(if (source == null) "Choose matching files" else "Add files from another folder") }
    }
    if (source != null && lookup == null) {
        Text("Selected files · ${source?.size}. Choose a matching .torrent above to supply missing layers offline. Existing layers must agree. Offline review never contacts peers or trackers.")
        OutlinedButton(enabled = canChoose(), modifier = touch, onClick = { source = null; problem = "" }) { Text("Clear selected files") }
    }
    fun checkPeers(donors: List<LocalStoppedSwarmReview.Sample>?) {
        if (canChoose() && canDiscover && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            val index = tracker
            val discoveryRequest = if (index == null) request else request.lookupVia(index) ?: return
            val selected = source
            problem = ""
            lookup = scope.launch(start = CoroutineStart.LAZY) {
                val read = begin()
                try {
                    val reviewed = withContext(Dispatchers.IO) {
                        try {
                            val payload = if (selected == null) null else
                                app.contentResolver.readLayerCopies(selected, donors.orEmpty()) ?: return@withContext null
                            if (!read.isActive) return@withContext null
                            val live = LocalEngineHolder.get(app, requireSpeedReadback = true)
                            val bytes = if (donors == null)
                                live.reviewPeerDefinition(discoveryRequest, app.cacheDir, layerSource = payload?.map { io.github.gamesbyian.chunks.engine.PieceBytes.Memory(it) }) { read.isActive }
                            else if (live === donorEngine)
                                LocalStoppedSwarmReview.draftLayers(live, discoveryRequest, app.cacheDir, donors, payload.orEmpty()) {
                                    read.isActive && LocalEngineHolder.current() === live
                                }
                            else null
                            bytes?.let { request.prepareDraft(it) }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) { null }
                    }
                    if (read.isActive) {
                        if (reviewed != null) onReview(read, reviewed)
                        else problem = if (selected == null && donors == null)
                            "Peers did not provide a complete, verified public definition. " +
                                if (request.v1Only) "Try again, or add the magnet as it is." else "You can check a matching .torrent or choose matching files."
                        else "Could not verify the selected files and the public peer metadata. Check the file, size and discovery settings."
                    }
                } finally {
                    source = null
                    finish(read)
                    lookup = null
                }
            }
            lookup?.start()
        }
    }
    if (donorEngine != null) {
        androidx.compose.runtime.key(request, donorEngine) {
            LocalLayerSourcePicker(donorEngine, null, canChoose(), { findingDonors = it }) { choices, total, _ ->
                Text("Choose a .torrent to check these files offline. Only peer metadata lookup contacts peers. " +
                    "No file contents or source transfer details are sent.")
                val count = source.orEmpty().size
                val extra = if (count == 0) "" else " and $count selected documents"
                val ready = canChoose() && count + choices.size <= LocalPeerLayers.MAX_COPIES
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(enabled = ready, modifier = place, onClick = { chooseDefinition(choices) }) {
                        Text("Check $total Local bytes$extra with a .torrent offline")
                    }
                    if (canDiscover) OutlinedButton(enabled = ready,
                        modifier = place, onClick = { checkPeers(choices) }) {
                        Text("Check $total Local bytes$extra with peer metadata")
                    }
                }
            }
        }
    }
    if (lookup != null) {
        OutlinedButton(onClick = { lookup?.cancel() }, modifier = touch) { Text("Cancel metadata check") }
    } else OutlinedButton(
        enabled = canChoose() && canDiscover, modifier = touch,
        onClick = {
            checkPeers(null)
        }) { Text(if (source == null) "Review metadata from peers" else "Check selected documents only with peer metadata") }
}

internal class LocalMagnetFiles(val files: List<DeclaredAddFile>, val skipped: Set<Int>)

/** Resolve BEP 53 only after the exact public definition is known. No transient all-files draft. */
internal fun LocalPeerDefinition.prepareDraft(bytes: ByteArray): PendingLocalAdd? {
    val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
    if (preview.isPrivate || !accepts(preview.identity)) return null
    val wanted = selected ?: return PendingLocalAdd(preview, bytes, namedPeers = namedPeers)
    val draft = selectedLocalDraft(bytes, preview, wanted) ?: return null
    return PendingLocalAdd(preview, bytes, proposedFiles = draft.proposedFiles, namedPeers = namedPeers)
}

private fun namedPeerText(peer: java.net.InetSocketAddress): String {
    val host = peer.address.hostAddress.orEmpty()
    return (if (':' in host) "[$host]" else host) + ":" + peer.port
}

/** Hand the reviewed magnet's own peers to exactly the transfer this Add registered, before any Start. */
internal fun connectNamedPeers(engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
                               added: io.github.gamesbyian.chunks.engine.LocalAddResult, draft: PendingLocalAdd) {
    val row = (added as? io.github.gamesbyian.chunks.engine.LocalAddResult.AddedStopped)?.status ?: return
    if (draft.namedPeers.isEmpty() || row.nativeReviewToken.isBlank()) return
    val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(draft.preview.identity, row.nativeReviewToken, row.savePath)
    for (peer in draft.namedPeers) engine.addReviewedPeer(owner, peer.address.hostAddress ?: continue, peer.port)
}

internal fun selectedLocalDraft(bytes: ByteArray, preview: io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview,
                               wanted: Set<Int>): PendingLocalAdd? {
    if (preview.isPrivate || wanted.isEmpty()) return null
    val files = AddFileChoices.declared(bytes) ?: return null
    if (files.size !in 1..AddFileChoices.MAX_LISTED) return null
    val payload = preview.files.filterNot { it.padding }
    if (payload.size != files.size || files.indices.any { files[it].sizeBytes != payload[it].sizeBytes }) return null
    val indices = files.mapTo(mutableSetOf()) { it.index }
    if (indices.size != files.size || !indices.containsAll(wanted)) return null
    return PendingLocalAdd(preview, bytes, proposedFiles = LocalMagnetFiles(files, indices - wanted))
}

@Composable
internal fun LocalPendingSelectionNote(draft: MagnetDraftCheck) {
    if (draft !is MagnetDraftCheck.Valid) return
    val selection = remember(draft.normalized) {
        io.github.gamesbyian.chunks.engine.LocalMagnetSelection.parse(draft.normalized)?.takeUnless { it.isEmpty }?.let {
            it.cardinality() to io.github.gamesbyian.chunks.engine.LocalMagnetSelection.describe(it, 12)
        }
    } ?: return
    Text("File indices requested · ${selection.first}. Numbering starts at 0 and includes padding. " +
        "Check file choices in Details after metadata arrives.\n${selection.second}")
}
