package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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
import io.github.gamesbyian.chunks.rpc.readAtMost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A cancellable review alongside the existing picker. Never submits an Add. */
@Composable
internal fun LocalPeerMetadataReview(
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
    var source by remember(request) { mutableStateOf<Uri?>(null) }
    var problem by remember(request) { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!choosing) return@rememberLauncherForActivityResult
        choosing = false
        if (uri == null || !enabled || lookup != null) return@rememberLauncherForActivityResult
        lookup = scope.launch(start = CoroutineStart.LAZY) {
            val read = begin()
            try {
                val reviewed = withContext(Dispatchers.IO) {
                    try {
                        val selected = SharedTorrentDocument.readLocal(app.contentResolver, uri)
                        request.matchDocument(selected.bytes)?.let {
                            PendingLocalAdd(TorrentMetainfoReader.reviewLocalFile(it), it)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null }
                }
                if (read.isActive) {
                    if (reviewed == null) problem = "Could not verify a matching public definition and all piece layers. The magnet is unchanged."
                    else onReview(read, reviewed)
                }
            } finally {
                finish(read)
                lookup = null
            }
        }
        lookup?.start()
    }
    val payloadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!choosingPayload) return@rememberLauncherForActivityResult
        choosingPayload = false
        if (uri == null || !enabled || lookup != null) return@rememberLauncherForActivityResult
        if (uri.scheme == "content") source = uri
        else problem = "Choose a file through the document picker."
    }
    fun canChoose() = enabled && !choosing && !choosingPayload && lookup == null
    val canDiscover = request.trackerHosts.isNotEmpty() || dht
    val discovery = when {
        request.trackerHosts.isNotEmpty() -> "Tracker tiers · " + request.trackerHosts.joinToString(" → ")
        dht -> "Find peers using DHT."
        else -> "No tracker. Enable DHT in Local options to find peers."
    }
    request.requiredV1?.let { v1 ->
        Text("Optional hybrid review · v1 $v1\nPeer lookup uses v2 only. Both hashes must match before review.")
    }
    Text("Public v2 metadata · ${request.digest}\n$discovery")
    Text("Peers, trackers and enabled discovery services can see your network address and the requested torrent. " +
        "This checks metadata for up to 30 seconds without adding a transfer or downloading files. " +
        "If piece layers are missing, choose a .torrent or check a matching file.")
    val touch = Modifier.heightIn(min = 48.dp)
    Text("To check offline, choose a matching public .torrent. Only trackers listed in this magnet are kept. " +
        "The file’s trackers and web seeds are ignored. The original is kept.")
    if (problem.isNotEmpty()) Text(problem)
    OutlinedButton(enabled = canChoose() && source == null, modifier = touch, onClick = {
        if (canChoose() && source == null) {
            problem = ""
            choosing = true
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: android.content.ActivityNotFoundException) {
                choosing = false
                problem = "No document picker is available."
            }
        }
    }) { Text("Check a .torrent against this magnet") }
    if (canDiscover && source == null) {
        Text("For a single file up to 8 MiB, Chunks can rebuild missing piece layers from your copy. " +
            "The file stays with its provider. Chunks reads it once and never sends its contents to peers or uses it as a download destination.")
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
        }) { Text("Choose a matching file") }
    } else if (source != null && lookup == null) {
        Text(if (canDiscover) "File selected. The next check reads it and contacts peers for this magnet."
            else "File selected. Peer lookup is unavailable.")
        OutlinedButton(modifier = touch, onClick = { source = null }) { Text("Clear selected file") }
    }
    if (lookup != null) {
        OutlinedButton(onClick = { lookup?.cancel() }, modifier = touch) { Text("Cancel metadata check") }
    } else OutlinedButton(
        enabled = canChoose() && canDiscover, modifier = touch,
        onClick = {
            if (canChoose() && canDiscover && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                val selected = source
                problem = ""
                lookup = scope.launch(start = CoroutineStart.LAZY) {
                    val read = begin()
                    try {
                        val reviewed = withContext(Dispatchers.IO) {
                            try {
                                val payload = selected?.let { uri ->
                                    app.contentResolver.openInputStream(uri)?.use { it.readAtMost(LocalPeerLayers.LIMIT + 1) }
                                        ?.takeIf { it.size in 1..LocalPeerLayers.LIMIT } ?: return@withContext null
                                }
                                if (!read.isActive) return@withContext null
                                val live = LocalEngineHolder.get(app, requireSpeedReadback = true)
                                val bytes = live.reviewPeerDefinition(request, app.cacheDir, layerSource = payload) { read.isActive }
                                bytes?.let { PendingLocalAdd(TorrentMetainfoReader.reviewLocalFile(it), it) }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) { null }
                        }
                        if (read.isActive && selected != null && reviewed == null) {
                            problem = "Could not verify this file and the public peer metadata. Check the file, size and discovery settings."
                        } else if (read.isActive) onReview(read, reviewed)
                    } finally {
                        source = null
                        finish(read)
                        lookup = null
                    }
                }
                lookup?.start()
            }
        }) { Text(if (source == null) "Review metadata from peers" else "Check file with peer metadata") }
}
