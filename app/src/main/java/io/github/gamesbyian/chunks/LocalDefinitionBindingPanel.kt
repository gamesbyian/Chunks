package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.engine.LocalDefinitionBinding
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine.BindingTracker
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An unresolved locator is only a way to find the current native registration. */
internal fun LocalTorrentEngine.definitionRecoveryTarget(expected: UnifiedTransferObservation): LocalTransferStatus? {
    if (!expected.localIdentityUnresolved || expected.started != false || expected.metadataPending != false ||
        expected.key.identity.v2 != null) return null
    val hash = expected.key.identity.v1 ?: return null
    return status(hash)?.takeIf {
        expected.matchesLocalLifecycle(it) && LocalDefinitionBinding.eligible(it) && registrationCurrent(it)
    }
}

@Composable
internal fun LocalDetailsDefinitionRecovery(expected: UnifiedTransferObservation, owner: DetailCopyOwner) {
    val engine = LocalEngineHolder.current() ?: return
    val allowed by rememberUpdatedState(owner.current)
    fun current() = allowed() && engine === LocalEngineHolder.current()
    key(engine, owner.generation, expected.key, expected.localRegistration, expected.reportedSaveFolder) {
        var row by remember { mutableStateOf<LocalTransferStatus?>(null) }
        LaunchedEffect(expected.started, expected.metadataPending, expected.localIdentityUnresolved) {
            row = withContext(Dispatchers.IO) {
                if (current()) engine.definitionRecoveryTarget(expected) else null
            }
        }
        val original = row
        if (original != null && current()) {
            LocalDefinitionBindingPanel(original, ::current) { review ->
                if (current() && review.engine === engine && review.original === original) {
                    LocalDetailsRuns.run(original.infoHash) {
                        val outcome = if (current() && engine.definitionRecoveryTarget(expected) != null)
                            engine.bindStoppedDefinition(review) else LocalDefinitionBinding.Outcome.BLOCKED
                        if (outcome == LocalDefinitionBinding.Outcome.VERIFIED)
                            "${outcome.message} Open the verified hybrid in Transfers for further actions."
                        else outcome.message
                    }
                }
            }
        }
    }
}

@Composable
internal fun LocalDefinitionBindingPanel(row: LocalTransferStatus, authorized: () -> Boolean = { true },
                                         onConfirm: (LocalDefinitionBinding) -> Unit) {
    val engine = LocalEngineHolder.current() ?: return
    val access by rememberUpdatedState(authorized)
    fun current() = access() && engine === LocalEngineHolder.current()
    key(engine, row.infoHash, row.nativeReviewToken, row.savePath) {
        val app = LocalContext.current.applicationContext
        val resolver = app.contentResolver
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val scope = rememberCoroutineScope()
        var choosing by remember { mutableStateOf(false) }
        var payload by remember { mutableStateOf(false) }
        var reading by remember { mutableStateOf(false) }
        var review by remember { mutableStateOf<LocalDefinitionBinding?>(null) }
        var problem by remember { mutableStateOf("") }
        var peerAvailable by remember { mutableStateOf(false) }
        var endpoints by remember { mutableStateOf(emptyList<BindingTracker>()) }
        var peerLookup by remember { mutableStateOf<Job?>(null) }
        LaunchedEffect(engine, row.nativeReviewToken, row.savePath) {
            endpoints = withContext(Dispatchers.IO) {
                try { engine.stoppedBindingTrackers(row) } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) { emptyList() }
            }
            peerAvailable = withContext(Dispatchers.IO) {
                try { engine.canReviewStoppedPeerBinding(row) } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) { false }
            }
        }
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) peerLookup?.cancel()
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                peerLookup?.cancel()
            }
        }
        var documents by remember { mutableStateOf(emptyList<Uri>()) }
        fun checkDocuments(uris: List<Uri>, useCopies: Boolean) {
            if (!current() || reading || choosing || uris.isEmpty()) return
            problem = ""
            payload = useCopies
            reading = true
            scope.launch {
                try {
                    review = withContext(Dispatchers.IO) {
                        if (useCopies) {
                            val copies = resolver.readLayerCopies(uris) ?: return@withContext null
                            LocalDefinitionBinding.fromPayload(engine, row, copies.map { io.github.gamesbyian.chunks.engine.PieceBytes.Memory(it) })
                        } else {
                            val uri = uris.singleOrNull() ?: return@withContext null
                            val bytes = SharedTorrentDocument.readPickedCandidate(resolver, uri) { current() }
                            LocalDefinitionBinding.review(engine, row, bytes)
                        }
                    }
                    if (review != null) documents = emptyList()
                    if (review == null) problem = "Could not confirm this public definition, piece layers and saved stopped state. Nothing was saved."
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    problem = "Could not read the selected file. Nothing was saved."
                } finally {
                    reading = false
                }
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (!choosing) return@rememberLauncherForActivityResult
            choosing = false
            if (!current() || uris.isEmpty()) return@rememberLauncherForActivityResult
            if (payload) {
                val combined = addLayerDocuments(documents, uris)
                if (combined == null) problem = "Choose up to 32 distinct documents. Your previous selection is unchanged."
                else documents = combined
            } else checkDocuments(uris, false)
        }
        val touch = Modifier.heightIn(min = 48.dp)
        val checked = review
        if (checked == null) {
            Text("Full identity unavailable. Check a matching public .torrent for this stopped transfer.")
            if (problem.isNotEmpty()) Text(problem)
            fun choose(checkPayload: Boolean) {
                if (!current() || choosing || reading) return
                payload = checkPayload
                choosing = true
                problem = ""
                try {
                    picker.launch(arrayOf("*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    choosing = false
                    problem = "No document picker available."
                }
            }
            OutlinedButton(enabled = !choosing && !reading, modifier = touch, onClick = { choose(false) }) {
                Text(if (reading) "Checking definition…" else "Check torrent definition")
            }
            Text("To rebuild missing piece layers, select a copy of each file larger than one piece (up to 32 files, 8 MiB total). " +
                "Chunks checks the copies locally without importing, sharing or changing them.")
            val canPick = !choosing && !reading
            OutlinedButton(enabled = canPick && documents.size < io.github.gamesbyian.chunks.engine.LocalPeerLayers.MAX_COPIES,
                modifier = touch, onClick = { choose(true) }) {
                Text(if (documents.isEmpty()) "Choose matching files" else "Add files from another folder")
            }
            if (documents.isNotEmpty()) {
                Text("Selected files · ${documents.size}. Rebuilding reads these files without contacting peers.")
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(enabled = canPick, modifier = place, onClick = { checkDocuments(documents, true) }) {
                        Text("Rebuild definition from matching files")
                    }
                    OutlinedButton(enabled = canPick, modifier = place, onClick = {
                        documents = emptyList()
                        problem = ""
                    }) { Text("Clear selected files") }
                }
            }
            LocalLayerDonorPanel(engine, row, canPick, documents, ::current, { reading = it }) { result ->
                payload = true
                documents = emptyList()
                problem = ""
                review = result
            }
            if (peerLookup != null) {
                OutlinedButton(onClick = { peerLookup?.cancel() }, modifier = touch) { Text("Cancel peer check") }
            } else {
                fun lookup(tracker: BindingTracker?) {
                    if (current() && !choosing && !reading && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        payload = true
                        reading = true
                        problem = ""
                        peerLookup = scope.launch {
                            try {
                                val checked = withContext(Dispatchers.IO) {
                                    if (tracker != null) engine.reviewStoppedTrackerBinding(row, app.cacheDir, tracker) { isActive && current() }
                                    else engine.reviewStoppedPeerBinding(row, app.cacheDir) { isActive && current() }
                                }
                                review = checked
                                if (checked == null) problem = "Peers did not provide a complete definition for this stopped transfer."
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                problem = "Could not check the stopped transfer with peers."
                            } finally {
                                peerLookup = null
                                reading = false
                            }
                        }
                    }
                }
                if (peerAvailable) {
                    Text("Check with DHT peers for up to 30 seconds. They can see your network address and this torrent’s hash. " +
                        "The transfer stays stopped while Chunks checks the definition and piece hashes.")
                    OutlinedButton(enabled = !choosing && !reading, modifier = touch, onClick = { lookup(null) }) {
                        Text("Check definition with DHT peers")
                    }
                }
                if (endpoints.isNotEmpty()) {
                    Text("Choose one tracker to ask for peers for up to 30 seconds. Only that tracker receives " +
                        "your configured announce address including any passkey. The tracker and peers can see your network " +
                        "address and torrent hash. DHT and local discovery stay off for this check. The transfer stays stopped.")
                    for (tracker in endpoints) {
                        OutlinedButton(enabled = !choosing && !reading, modifier = touch, onClick = { lookup(tracker) }) {
                            Text("Check with ${tracker.host} (${tracker.scheme}) · tracker ${tracker.index + 1}, tier ${tracker.tier + 1}")
                        }
                    }
                }
            }
        } else {
            Text("Local · ${row.name}\n${row.savePath}")
            checked.identity.v1?.let { Text("v1 · $it") }
            Text("v2 · ${checked.identity.v2}\nDefinition SHA-256 · ${checked.sha256}")
            if (payload) Text("Save the rebuilt definition without tracker or web seed addresses. " +
                "The current trackers and files stay unchanged. The transfer stays stopped with no downloaded pieces.")
            else Text("Save the complete definition with this transfer. It may include private tracker or web seed links " +
                "that can travel with an exported definition. This keeps the current trackers and files unchanged and leaves the transfer stopped.")
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(modifier = place, onClick = {
                    review = null
                    if (current()) onConfirm(checked)
                }) { Text("Save verified definition") }
                OutlinedButton(modifier = place, onClick = { review = null }) { Text("Cancel") }
            }
        }
    }
}
