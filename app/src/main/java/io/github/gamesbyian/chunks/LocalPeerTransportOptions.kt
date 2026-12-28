package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalPeerTransports
import io.github.gamesbyian.chunks.engine.LocalHandshake
import io.github.gamesbyian.chunks.engine.LocalTransportStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LocalTransportReview(
    val saved: LocalPeerTransports, val engine: LocalTorrentEngine?, val running: LocalTransportStatus?
) {
    val editable get() = if (engine == null) running == null else running?.verified == true
}

internal fun LocalPeerTransports.description(): String {
    fun names(tcp: Boolean, utp: Boolean) = when {
        tcp && utp -> "TCP and uTP"
        tcp -> "TCP"
        utp -> "uTP"
        else -> "none"
    }
    return "Incoming ${names(acceptTcp, acceptUtp)} · Outgoing ${names(dialTcp, dialUtp)} · ${handshake.label}"
}

@Composable
internal fun LocalPeerTransportOptions(modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext
    TransportEditor(modifier, { LocalEngineHolder.transportReview(app) },
        { before, target -> LocalEngineHolder.saveTransports(app, before, target) })
}

@Composable
internal fun TransportEditor(modifier: Modifier, read: () -> LocalTransportReview,
    write: (LocalTransportReview, LocalPeerTransports) -> Boolean) {
    val scope = rememberCoroutineScope()
    var observed by remember { mutableStateOf<LocalTransportReview?>(null) }
    var draft by remember { mutableStateOf(LocalPeerTransports()) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }

    suspend fun refresh(before: LocalTransportReview? = null, target: LocalPeerTransports? = null) {
        var committed = false
        val latest = withContext(Dispatchers.IO) {
            try {
                if (before != null && target != null) committed = write(before, target)
                read()
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { null }
        }
        observed = latest
        confirming = false
        latest?.let { draft = it.saved }
        busy = false
        notice = when {
            latest == null || !latest.editable -> "Peer transport settings unavailable. Refresh to check again."
            target == null -> ""
            committed && latest.saved == target -> "Peer transports saved for the next engine start."
            else -> "Could not confirm the change. Review the latest values."
        }
    }
    LaunchedEffect(Unit) { refresh() }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(SettingsRegistry.localPeerTransports.label, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium)
        val current = observed
        if (current != null) {
            Text("Saved · " + current.saved.description())
            val live = current.running
            if (current.engine == null) Text("Local engine stopped at last refresh.")
            if (live != null) {
                Text("Running at last refresh · " + live.effective.description())
                if (live.proxied) Text("Peer proxy active at last refresh.")
                if (live.startup != current.saved) Text("Changes pending until the next Local engine start.")
            }
            Text("A peer proxy blocks incoming peers and outgoing uTP. VPN requirements still apply.")
            if (!current.saved.dialTcp) Text("With a peer proxy, the saved choices allow no peer connections.")
            if (current.editable && !confirming) {
                fun edit(next: LocalPeerTransports) { draft = next; notice = "" }
                LocalPolicySwitch("Accept incoming TCP", draft.acceptTcp, !busy) { edit(draft.copy(acceptTcp = it)) }
                LocalPolicySwitch("Accept incoming uTP", draft.acceptUtp, !busy) { edit(draft.copy(acceptUtp = it)) }
                LocalPolicySwitch("Allow outgoing TCP", draft.dialTcp, !busy) { edit(draft.copy(dialTcp = it)) }
                LocalPolicySwitch("Allow outgoing uTP", draft.dialUtp, !busy) { edit(draft.copy(dialUtp = it)) }
                Text("BitTorrent peer encryption")
                Text("Message Stream Encryption (MSE) provides legacy obfuscation. It does not hide your address, " +
                    "authenticate peers or change HTTPS tracker trust. Prefer still permits plaintext. " +
                    "Require can exclude peers and stall transfers.")
                LocalHandshake.entries.forEach { mode ->
                    androidx.compose.material3.FilterChip(selected = draft.handshake == mode, enabled = !busy,
                        onClick = { edit(draft.copy(handshake = mode)) }, label = { Text(mode.label) },
                        modifier = Modifier.heightIn(min = 48.dp))
                }
                TextButton(onClick = { edit(LocalPeerTransports()) }, enabled = !busy) { Text("Use peer transport defaults") }
                if (!draft.dialTcp && !draft.dialUtp) Text("Keep at least one outgoing protocol.")
                else if (draft != current.saved) Button(onClick = { confirming = true }, enabled = !busy) {
                    Text("Review peer transports")
                }
            } else if (confirming) {
                Text("Next start · " + draft.description(), Modifier.semantics { heading() })
                Text("Applies to all Local transfers on the next engine start. Existing connections stay open. " +
                    "Allowing more peers can expose your address. Restricting connections can stall transfers.")
                Text("These choices affect BitTorrent peer connections only. Listening ports can stay open. " +
                    "Tracker, web seed and discovery traffic have separate settings.")
                if (current.saved.handshake == LocalHandshake.REQUIRE && draft.handshake != LocalHandshake.REQUIRE)
                    Text("This change permits plaintext peer payloads on the next start.")
                if (!draft.dialTcp) Text("With a peer proxy this leaves no way to connect to peers.")
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button(onClick = {
                        busy = true
                        val target = draft
                        scope.launch { refresh(current, target) }
                    }, enabled = !busy, modifier = place) { Text("Save peer transports") }
                    TextButton(onClick = { confirming = false; draft = current.saved }, enabled = !busy, modifier = place) { Text("Cancel") }
                }
            }
        }
        if (!busy && !confirming) TextButton(onClick = { busy = true; scope.launch { refresh() } }) {
            Text("Refresh peer transports")
        }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
