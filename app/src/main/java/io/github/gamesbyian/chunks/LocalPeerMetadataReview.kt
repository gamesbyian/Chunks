package io.github.gamesbyian.chunks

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
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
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
    val discovery = when {
        request.trackerHosts.isNotEmpty() -> "Tracker tiers · " + request.trackerHosts.joinToString(" → ")
        dht -> "Find peers using DHT."
        else -> "No tracker. Enable DHT in Local options to find peers."
    }
    Text("Public v2 metadata · ${request.digest}\n$discovery")
    Text("Peers, trackers and enabled discovery services can see your network address and the requested torrent. " +
        "This checks metadata for up to 30 seconds without adding a transfer or downloading files. " +
        "If separate piece layers are needed, open the .torrent file.")
    val touch = Modifier.heightIn(min = 48.dp)
    Text("To check offline, choose a matching public .torrent. Only trackers listed in this magnet are kept. " +
        "The file’s trackers and web seeds are ignored. The original is kept.")
    if (problem.isNotEmpty()) Text(problem)
    OutlinedButton(enabled = enabled && !choosing && lookup == null, modifier = touch, onClick = {
        if (enabled && !choosing && lookup == null) {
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
    if (lookup != null) {
        OutlinedButton(onClick = { lookup?.cancel() }, modifier = touch) { Text("Cancel metadata check") }
    } else OutlinedButton(
        enabled = enabled && !choosing && (request.trackerHosts.isNotEmpty() || dht), modifier = touch,
        onClick = {
            if (enabled && lookup == null && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                lookup = scope.launch(start = CoroutineStart.LAZY) {
                    val read = begin()
                    try {
                        val reviewed = withContext(Dispatchers.IO) {
                            try {
                                val live = LocalEngineHolder.get(app, requireSpeedReadback = true)
                                val bytes = live.reviewPeerDefinition(request, app.cacheDir) { read.isActive }
                                bytes?.let { PendingLocalAdd(TorrentMetainfoReader.reviewLocalFile(it), it) }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) { null }
                        }
                        if (read.isActive) onReview(read, reviewed)
                    } finally {
                        finish(read)
                        lookup = null
                    }
                }
                lookup?.start()
            }
        }) { Text("Review metadata from peers") }
}
