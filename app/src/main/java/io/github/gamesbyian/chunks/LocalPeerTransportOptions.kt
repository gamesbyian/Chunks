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
import io.github.gamesbyian.chunks.l10n.tr

internal data class LocalTransportReview(
    val saved: LocalPeerTransports, val engine: LocalTorrentEngine?, val running: LocalTransportStatus?
) {
    val editable get() = if (engine == null) running == null else running?.verified == true
}

internal fun LocalPeerTransports.description(): String {
    fun names(tcp: Boolean, utp: Boolean) = when {
        tcp && utp -> tr("common.tcp_and_utp", "TCP and uTP")
        tcp -> "TCP"
        utp -> "uTP"
        else -> tr("common.none_2", "none")
    }
    return tr("local_peer_transport_options.incoming_outgoing",
        "Incoming {names} · Outgoing {names2} · {handshakeLabel}",
        names(acceptTcp, acceptUtp), names(dialTcp, dialUtp), handshake.label)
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
            latest == null || !latest.editable -> tr("local_peer_transport_options.peer_transport_settings_unavailable_refresh_to_check",
                "Peer transport settings unavailable. Refresh to check again.")
            target == null -> ""
            committed && latest.saved == target -> tr("local_peer_transport_options.peer_transports_saved_for_the_next_engine",
                "Peer transports saved for the next engine start.")
            else -> tr("local_peer_transport_options.could_not_confirm_the_change_review_the",
                "Could not confirm the change. Review the latest values.")
        }
    }
    LaunchedEffect(Unit) { refresh() }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(SettingsRegistry.localPeerTransports.label, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium)
        val current = observed
        if (current != null) {
            Text(tr("local_peer_transport_options.saved", "Saved · {savedDescription}", current.saved.description()))
            val live = current.running
            if (current.engine == null) Text(tr("local_peer_transport_options.local_engine_stopped_at_last_refresh",
                "Local engine stopped at last refresh."))
            if (live != null) {
                Text(tr("local_peer_transport_options.running_at_last_refresh",
                    "Running at last refresh · {effectiveDescription}",
                    live.effective.description()))
                if (live.proxied) Text(tr("local_peer_transport_options.peer_proxy_active_at_last_refresh",
                    "Peer proxy active at last refresh."))
                if (live.startup != current.saved) Text(tr("local_peer_transport_options.changes_pending_until_the_next_local_engine",
                    "Changes pending until the next Local engine start."))
            }
            Text(tr("local_peer_transport_options.a_peer_proxy_blocks_incoming_peers_and",
                "A peer proxy blocks incoming peers and outgoing uTP. VPN requirements still apply."))
            if (!current.saved.dialTcp) Text(tr("local_peer_transport_options.with_a_peer_proxy_the_saved_choices",
                "With a peer proxy, the saved choices allow no peer connections."))
            if (current.editable && !confirming) {
                fun edit(next: LocalPeerTransports) { draft = next; notice = "" }
                LocalPolicySwitch(tr("local_peer_transport_options.accept_incoming_tcp", "Accept incoming TCP"), draft.acceptTcp, !busy) { edit(draft.copy(acceptTcp = it)) }
                LocalPolicySwitch(tr("local_peer_transport_options.accept_incoming_utp", "Accept incoming uTP"), draft.acceptUtp, !busy) { edit(draft.copy(acceptUtp = it)) }
                LocalPolicySwitch(tr("local_peer_transport_options.allow_outgoing_tcp", "Allow outgoing TCP"), draft.dialTcp, !busy) { edit(draft.copy(dialTcp = it)) }
                LocalPolicySwitch(tr("local_peer_transport_options.allow_outgoing_utp", "Allow outgoing uTP"), draft.dialUtp, !busy) { edit(draft.copy(dialUtp = it)) }
                Text(tr("local_peer_transport_options.bittorrent_peer_encryption", "BitTorrent peer encryption"))
                Text(tr("local_peer_transport_options.message_stream_encryption_mse_provides_legacy_obfuscatio",
                    "Message Stream Encryption (MSE) provides legacy obfuscation. It does not hide your address, authenticate peers " +
                    "or change HTTPS tracker trust. Prefer still permits plaintext. Require can exclude peers and stall transfers."))
                LocalHandshake.entries.forEach { mode ->
                    androidx.compose.material3.FilterChip(selected = draft.handshake == mode, enabled = !busy,
                        onClick = { edit(draft.copy(handshake = mode)) }, label = { Text(mode.label) },
                        modifier = Modifier.heightIn(min = 48.dp))
                }
                TextButton(onClick = { edit(LocalPeerTransports()) }, enabled = !busy) { Text(tr("local_peer_transport_options.use_peer_transport_defaults",
                    "Use peer transport defaults")) }
                if (!draft.dialTcp && !draft.dialUtp) Text(tr("local_peer_transport_options.keep_at_least_one_outgoing_protocol",
                    "Keep at least one outgoing protocol."))
                else if (draft != current.saved) Button(onClick = { confirming = true }, enabled = !busy) {
                    Text(tr("local_peer_transport_options.review_peer_transports", "Review peer transports"))
                }
            } else if (confirming) {
                Text(tr("local_peer_transport_options.next_start", "Next start · {draftDescription}", draft.description()), Modifier.semantics { heading() })
                Text(tr("local_peer_transport_options.applies_to_all_local_transfers_on_the",
                    "Applies to all Local transfers on the next engine start. Existing connections stay open. Allowing more peers can " +
                    "expose your address. Restricting connections can stall transfers."))
                Text(tr("local_peer_transport_options.these_choices_affect_bittorrent_peer_connections_only",
                    "These choices affect BitTorrent peer connections only. Listening ports can stay open. Tracker, web seed and " +
                    "discovery traffic have separate settings."))
                if (current.saved.handshake == LocalHandshake.REQUIRE && draft.handshake != LocalHandshake.REQUIRE)
                    Text(tr("local_peer_transport_options.this_change_permits_plaintext_peer_payloads_on",
                        "This change permits plaintext peer payloads on the next start."))
                if (!draft.dialTcp) Text(tr("local_peer_transport_options.with_a_peer_proxy_this_leaves_no",
                    "With a peer proxy this leaves no way to connect to peers."))
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button(onClick = {
                        busy = true
                        val target = draft
                        scope.launch { refresh(current, target) }
                    }, enabled = !busy, modifier = place) { Text(tr("local_peer_transport_options.save_peer_transports",
                        "Save peer transports")) }
                    TextButton(onClick = { confirming = false; draft = current.saved }, enabled = !busy, modifier = place) { Text(tr("common.cancel",
                        "Cancel")) }
                }
            }
        }
        if (!busy && !confirming) TextButton(onClick = { busy = true; scope.launch { refresh() } }) {
            Text(tr("local_peer_transport_options.refresh_peer_transports", "Refresh peer transports"))
        }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
