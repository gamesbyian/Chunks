package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.media.MediaManagerImport
import io.github.gamesbyian.chunks.media.PlexLibraryScan
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PlexLibraryConnectionControl() {
    var opened by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { opened = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("Connect to a Plex library")
    }
    if (opened) PlexLibraryDialog(onClose = { opened = false })
}

@Composable
internal fun CompletionPlexOptions() {
    val context = LocalContext.current.applicationContext
    val offers by LocalCompletionNotices.pendingHandoffs.collectAsState()
    val revision = TransferPrivacyPolicyStore.revision
    var review by remember(revision) { mutableStateOf<CompletionHandoffOffer?>(null) }
    for (offer in offers.filter { it.kind == CompletionHandoffKind.PLEX_SCAN && it.privacyRevision == revision }) {
        OutlinedButton(onClick = { review = offer }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Review Plex library scan for rule ${offer.ruleId}")
        }
    }
    val item = review ?: return
    if (LocalCompletionNotices.handoffAllowed(context, item)) PlexLibraryDialog(item, item in offers) { review = null }
}

@Composable
private fun PlexLibraryDialog(event: CompletionHandoffOffer? = null, eventPending: Boolean = true, onClose: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val scanner = remember(app) { PlexLibraryScan(MediaManagerImport.Receipts.forApp(app)) }
    val active = remember { AtomicBoolean(true) }
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var checked by remember { mutableStateOf<PlexLibraryScan.Snapshot?>(null) }
    var selected by remember { mutableStateOf<PlexLibraryScan.Library?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun allowed() = active.get() && (event == null || LocalCompletionNotices.handoffAllowed(app, event))

    fun run(action: suspend () -> Unit) {
        if (job != null || !allowed()) return
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try { action() } finally { job = null }
        }
        job = request
        request.start()
    }
    fun close() {
        active.set(false)
        job?.cancel()
        token = ""
        checked = null
        selected = null
        onClose()
    }
    fun readLibraries() {
        if (PlexLibraryScan.endpoint(address) == null || !PlexLibraryScan.validToken(token)) return
        val requestedAddress = address
        val requestedToken = token
        run {
            checked = null
            selected = null
            confirming = false
            val response = scanner.read(requestedAddress, requestedToken)
            if (allowed()) {
                checked = response
                notice = if (response == null) "Could not verify the Plex server and its library list."
                else if (response.libraries.isEmpty()) "This Plex server returned an empty library list." else null
            }
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) close() }
        lifecycle.addObserver(observer)
        onDispose {
            active.set(false)
            lifecycle.removeObserver(observer)
        }
    }

    AlertDialog(onDismissRequest = ::close, title = { Text("Plex library connection") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Use your Plex server’s public HTTPS address and a Plex token. Chunks keeps the token here until you close this dialog.")
            if (event != null) Text("The selected files finished on this device. The scan reads files Plex already has access to.")
            OutlinedTextField(address, { if (it.length <= 2048) {
                address = it; checked = null; selected = null; confirming = false; notice = null
            } }, modifier = target, label = { Text("Plex HTTPS address") }, singleLine = true, enabled = job == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            SecurePasswordInput(token, { if (it.length <= 128) {
                token = it; checked = null; selected = null; confirming = false; notice = null
            } }, label = "Plex token", enabled = job == null, onGo = ::readLibraries)
            OutlinedButton(onClick = ::readLibraries, enabled = job == null &&
                PlexLibraryScan.endpoint(address) != null && PlexLibraryScan.validToken(token), modifier = target) {
                Text("Read Plex libraries")
            }
            val server = checked
            if (server != null) {
                val library = selected
                if (library == null) {
                    for (option in server.libraries) OutlinedButton(onClick = { selected = option; notice = null },
                        enabled = job == null, modifier = target) { Text("${option.title} · ${option.type} · Library ${option.key}") }
                } else {
                    Text("${library.title} · ${library.type} · Library ${library.key}")
                    Text(server.endpoint)
                    val ready = library.scanning == false
                    if (library.scanning == true) Text("Plex reports a scan already in progress.")
                    else if (!ready) Text("Plex did not report enough scanner state to review a new request.")
                    if (confirming) {
                        Text("Ask Plex to scan this library for changes. Plex decides what it can add to its library.")
                        LocalTransferConfirmationActions("Request this Plex scan", "Cancel", enabled = job == null && eventPending, onConfirm = {
                            if (!allowed() || checked !== server || selected !== library || !ready || !eventPending)
                                return@LocalTransferConfirmationActions
                            val requestedToken = token
                            run {
                                val claimed = AtomicBoolean(false)
                                val outcome = scanner.request(server, library, requestedToken, beforeDispatch = {
                                    (event == null || LocalCompletionNotices.claimHandoff(app, event)).also(claimed::set)
                                }, authorized = ::allowed)
                                if (event != null && claimed.get()) settleCompletionPlexReceipt(app, event, outcome)
                                if (allowed()) {
                                    notice = plexRequestText(outcome)
                                    confirming = false
                                }
                            }
                        }, onCancel = { if (job == null) confirming = false })
                    } else {
                        OutlinedButton(onClick = { confirming = true; notice = null }, enabled = job == null && ready && eventPending, modifier = target) {
                            Text("Review library scan")
                        }
                        OutlinedButton(onClick = {
                            val requestedToken = token
                            run {
                                val status = scanner.check(server, library, requestedToken)
                                if (allowed()) notice = plexScanText(status)
                            }
                        }, enabled = job == null, modifier = target) { Text("Check scan status") }
                        OutlinedButton(onClick = { selected = null; notice = null }, enabled = job == null, modifier = target) {
                            Text("Choose another library")
                        }
                    }
                }
            }
            val status = notice ?: "Contacting Plex…".takeIf { job != null }
            status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            if (event != null && eventPending) TextButton(onClick = {
                LocalCompletionNotices.dismissHandoff(event)
                close()
            }, enabled = job == null, modifier = Modifier.heightIn(min = 48.dp)) { Text("Discard Plex handoff") }
        }
    }, confirmButton = { TextButton(onClick = ::close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") } })
}

private suspend fun settleCompletionPlexReceipt(context: android.content.Context, event: CompletionHandoffOffer,
                                                outcome: PlexLibraryScan.RequestStatus) {
    val settled = when (outcome) {
        PlexLibraryScan.RequestStatus.ACKNOWLEDGED -> LocalCompletionWatches.Outcome.PLEX_SCAN_ACKNOWLEDGED
        PlexLibraryScan.RequestStatus.NOT_SENT, PlexLibraryScan.RequestStatus.ALREADY_RECORDED -> LocalCompletionWatches.Outcome.PLEX_SCAN_NOT_SENT
        PlexLibraryScan.RequestStatus.DELIVERY_UNCERTAIN -> return
    }
    withContext(NonCancellable + Dispatchers.IO) { LocalCompletionNotices.recordHandoff(context, event, settled) }
}

private fun plexRequestText(status: PlexLibraryScan.RequestStatus): String = when (status) {
    PlexLibraryScan.RequestStatus.NOT_SENT -> "No scan request was sent. Read the libraries again before retrying."
    PlexLibraryScan.RequestStatus.ALREADY_RECORDED -> "A request is already recorded for this library. Check scan status."
    PlexLibraryScan.RequestStatus.ACKNOWLEDGED -> "Plex acknowledged the request. Check scan status to see what Plex reports."
    PlexLibraryScan.RequestStatus.DELIVERY_UNCERTAIN -> "Plex may have received the request. Check scan status before any new review."
}

private fun plexScanText(status: PlexLibraryScan.ScanStatus): String = when (status) {
    PlexLibraryScan.ScanStatus.NO_REQUEST -> "No request is recorded on this device for this library."
    PlexLibraryScan.ScanStatus.BASELINE_UNAVAILABLE -> "The previous scan state is unavailable. This request cannot be reconciled."
    PlexLibraryScan.ScanStatus.SCAN_RUNNING -> "Plex reports that this library is scanning."
    PlexLibraryScan.ScanStatus.NEW_SCAN_REPORTED -> "Plex reports a newer completed scan for this library. Check Plex for individual files."
    PlexLibraryScan.ScanStatus.WAITING_FOR_SCAN -> "Plex has yet to report a newer completed scan for this library."
    PlexLibraryScan.ScanStatus.CHECK_FAILED -> "Could not verify the same Plex library’s current scanner state."
}
