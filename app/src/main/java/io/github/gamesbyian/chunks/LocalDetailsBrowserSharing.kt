package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome
import io.github.gamesbyian.chunks.engine.LocalBrowserShareStatus
import io.github.gamesbyian.chunks.engine.LocalTrackerState
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class BrowserSharingReading(val status: LocalBrowserShareStatus?)

internal fun LocalDetailsPort.readBrowserSharing(hash: String, expected: UnifiedTransferObservation?): BrowserSharingReading? {
    if (expected == null) return BrowserSharingReading(browserSharing(hash))
    if (expected.key.identity.v1 != hash) return null
    return readVerifiedSources(expected) { BrowserSharingReading(browserSharing(it)) }
}

/**
 * O108: share one running public transfer with WebTorrent browsers over WebRTC, through a wss
 * signaling service the person types. Off by default and collapsed; never saved, and it ends when
 * Chunks restarts. Status is read off the main thread.
 */
@Composable
internal fun LocalDetailsBrowserSharing(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    expected: UnifiedTransferObservation? = null
) {
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestEngine by rememberUpdatedState(engine)
    val owner = remember(infoHash, expected?.key, expected?.localRegistration,
        expected?.reportedSaveFolder, expected?.localIdentityUnresolved) { Any() }
    var refresh by remember(owner) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    var view by remember(owner, expanded, revision, refresh) { mutableStateOf<BrowserSharingReading?>(null) }
    var loading by remember(owner, expanded, revision, refresh) { mutableStateOf(true) }
    LaunchedEffect(owner, expanded, revision, refresh, lifecycle) {
        if (!expanded) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            loading = true
            do {
                val reading = withContext(Dispatchers.IO) {
                    try { latestEngine()?.readBrowserSharing(infoHash, expected) }
                    catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                }
                view = reading
                loading = false
                if (reading?.status == null) break
                delay(5_000)
            } while (true)
        }
    }
    OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_BROWSER_SHARING)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide browser sharing" else "Share with browsers…")
    }
    if (expanded) androidx.compose.runtime.key(owner) {
        BrowserSharingBody(infoHash, locked, view, loading, change, expected) { refresh++ }
    }
}

@Composable
private fun BrowserSharingBody(
    infoHash: String, locked: Boolean, view: BrowserSharingReading?, loading: Boolean,
    change: (block: (LocalDetailsPort) -> String?) -> Unit, expected: UnifiedTransferObservation?,
    refresh: () -> Unit
) {
    // Not saveable: a signaling address is the person's choice for this session only.
    var address by remember(infoHash) { mutableStateOf("") }
    var stun by remember(infoHash) { mutableStateOf("") }
    val status = view?.status
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(BROWSER_SHARING_EXPLANATION, style = MaterialTheme.typography.bodySmall)
        if (loading) {
            Text("Checking browser sharing…")
        } else if (view == null) {
            Text("Could not confirm browser sharing for this transfer. Refresh to check again.",
                style = MaterialTheme.typography.bodySmall)
        } else if (status != null) {
            Text("Connection counts refresh every five seconds while this panel is visible.", style = MaterialTheme.typography.bodySmall)
            Text(browserSharingLine(status), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = { change { port -> browserSharingFeedback(port.stopBrowserSharing(infoHash)) } },
                enabled = !locked,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_BROWSER_SHARING_STOP)
            ) { Text("Stop sharing with browsers") }
        } else {
            OutlinedTextField(
                value = address, onValueChange = { address = it.take(512) },
                label = { Text("Signaling address (wss://…)") }, singleLine = true, enabled = !locked,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_LOCAL_BROWSER_SHARING_ADDRESS))
            Text("Optional: a STUN service helps browsers on other networks reach this device. It sees this device's public IP " +
                "address. No service is contacted when this is empty. Some networks still block direct connections.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = stun, onValueChange = { stun = it.take(270) },
                label = { Text("STUN service (host:port), optional") }, singleLine = true, enabled = !locked,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            OutlinedButton(
                onClick = {
                    val proposed = address
                    val service = stun
                    val registration = expected?.localRegistration
                    change { port ->
                        val outcome = port.startBrowserSharing(infoHash, registration, proposed, service)
                        if (outcome == LocalBrowserShareOutcome.STARTED) address = ""
                        browserSharingFeedback(outcome)
                    }
                },
                enabled = !locked && address.isNotBlank() && expected?.localIdentityUnresolved != true,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_BROWSER_SHARING_START)
            ) { Text("Start sharing with browsers") }
        }
        OutlinedButton(onClick = refresh, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Refresh browser sharing")
        }
    }
}

internal const val BROWSER_SHARING_EXPLANATION =
    "Lets web browsers that use WebTorrent download this transfer from this device over WebRTC, found " +
        "through a signaling service you choose. The service and every browser that connects can see this " +
        "device's local network and public IP addresses and which torrent it shares, and browsers can pass what they receive on to others. " +
        "Not available for private torrents, or while a peer proxy, VPN required or anonymous mode is on. " +
        "It ends when you stop it or Chunks restarts, and is never added to a shared .torrent file."

internal fun browserSharingLine(status: LocalBrowserShareStatus): String {
    val state = when (status.state) {
        LocalTrackerState.WORKING -> "responding"
        LocalTrackerState.CONTACTING -> "contacting"
        LocalTrackerState.FAILING -> "not responding (${status.failures} failed ${if (status.failures == 1) "try" else "tries"})"
        LocalTrackerState.NOT_CONTACTED -> "not announced to now"
    }
    val reply = status.message?.let { " The service replied: $it." }.orEmpty()
    val origin = if (status.requestedHere) "" else " Sharing was found on this transfer without a request in this session."
    val service = status.stun?.let { " STUN service: $it." }.orEmpty()
    return "Sharing through ${status.host.ifEmpty { "an unreadable address" }}: $state.$reply$service " +
        "Browsers connected now: ${status.browserPeers}. Browser connections this session: ${status.browserConnections}. " +
        "Stopping ends new browser connections; browsers already connected stay until they leave or this transfer stops.$origin"
}

internal fun browserSharingFeedback(outcome: LocalBrowserShareOutcome): String = when (outcome) {
    LocalBrowserShareOutcome.STARTED -> "Sharing with browsers. Browser download is only available once a browser connects."
    LocalBrowserShareOutcome.STOPPED -> "Browser sharing stopped. This transfer no longer announces to the signaling service."
    LocalBrowserShareOutcome.INVALID_ADDRESS ->
        "Not started. Enter a wss:// address with a host, and no user name, query or fragment."
    LocalBrowserShareOutcome.INVALID_STUN -> "Not started. Enter the STUN service as host:port, or leave it empty."
    LocalBrowserShareOutcome.OTHER_STUN -> "Not started. Another transfer is shared with a different STUN choice. " +
        "Use the same one, or stop sharing that transfer first."
    LocalBrowserShareOutcome.NETWORK_PROTECTED ->
        "Not started. Browser connections would not use the peer proxy, VPN required or anonymous mode that is on."
    LocalBrowserShareOutcome.PRIVATE -> "Not started. A private torrent is shared only through its own trackers."
    LocalBrowserShareOutcome.NEEDS_ALL_TIERS -> "Not started. Turn on Announce to every tier in Local tracker settings " +
        "first. Otherwise the signaling service is skipped once another tracker answers. Turning it off ends browser sharing."
    LocalBrowserShareOutcome.NO_V1 -> "Not started. Browsers can only download torrents that have a v1 identity."
    LocalBrowserShareOutcome.NOT_RUNNING -> "Not started. Start this transfer and wait for its files first."
    LocalBrowserShareOutcome.NOT_FOUND -> "Not changed. This transfer is no longer in the local engine."
    LocalBrowserShareOutcome.CHANGED -> "Not changed. This transfer or its tracker list changed; refresh and review it again."
    LocalBrowserShareOutcome.UNCONFIRMED -> "Requested, but the result could not be confirmed. Refresh to see the current state."
}
