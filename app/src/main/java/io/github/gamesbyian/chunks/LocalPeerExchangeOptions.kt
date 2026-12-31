package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal data class PeerExchangeReview(val blocked: Boolean, val engine: LocalTorrentEngine?, val runningBlock: Boolean?)

@Composable
internal fun LocalPeerExchangeOptions(modifier: Modifier) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var review by remember { mutableStateOf<PeerExchangeReview?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }
    suspend fun refresh(before: PeerExchangeReview? = null) {
        var committed = false
        val latest = withContext(Dispatchers.IO) {
            try {
                if (before != null) committed = LocalEngineHolder.changeExchange(app, before)
                LocalEngineHolder.exchangeReview(app)
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { null }
        }
        review = latest
        confirming = false
        busy = false
        notice = when {
            latest == null -> tr("local_peer_exchange_options.peer_exchange_settings_unavailable", "Peer exchange settings unavailable.")
            before == null -> ""
            committed && latest.blocked != before.blocked -> tr("local_peer_exchange_options.peer_exchange_policy_saved_for_the_next",
                "Peer exchange policy saved for the next engine start.")
            else -> tr("local_peer_exchange_options.could_not_confirm_the_change_check_the",
                "Could not confirm the change. Check the current settings before trying again.")
        }
    }
    LaunchedEffect(app) { refresh() }
    val touch = Modifier.heightIn(min = 48.dp)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(SettingsRegistry.localPeerExchange.label, Modifier.semantics { heading() })
        Text(tr("local_peer_exchange_options.peer_exchange_pex_shares_peer_addresses_with",
            "Peer exchange (PEX) shares peer addresses with connected peers. Blocking it can make peers harder to find. The extension " +
            "can still appear in handshakes. Other peers can still introduce you."))
        val current = review
        if (current != null) {
            fun label(block: Boolean) = if (block) tr("local_peer_exchange_options.blocked", "blocked") else tr("local_peer_exchange_options.use_transfer_settings",
                "use transfer settings")
            Text(tr("local_peer_exchange_options.next_engine_start", "Next engine start · {blocked}", label(current.blocked)))
            Text(tr("local_peer_exchange_options.running_policy_at_last_check",
                "Running policy at last check · {runningBlock}",
                (current.runningBlock?.let { label(it) } ?: tr("local_peer_exchange_options.engine_not_running",
                "engine not running"))))
            if (current.runningBlock != null && current.runningBlock != current.blocked)
                Text(tr("local_peer_exchange_options.the_running_policy_has_not_changed", "The running policy has not changed."))
            if (!confirming) {
                OutlinedButton({ confirming = true; notice = "" }, touch, enabled = !busy) {
                    Text(if (current.blocked) tr("local_peer_exchange_options.review_using_transfer_settings",
                        "Review using transfer settings") else tr("local_peer_exchange_options.review_blocking_peer_exchange",
                        "Review blocking peer exchange"))
                }
            } else {
                Text(tr("local_peer_exchange_options.this_affects_all_local_transfers_and_metadata",
                    "This affects all Local transfers and metadata requests from the next engine start. It does not restart the " +
                    "engine or change DHT or local network discovery."))
                Text(if (!current.blocked) tr("local_peer_exchange_options.saved_transfer_flags_can_keep_peer_exchange",
                    "Saved transfer flags can keep peer exchange off even after you lift the block.")
                    else tr("local_peer_exchange_options.new_transfers_can_exchange_peers_pending_magnets",
                        "New transfers can exchange peers. Pending magnets can use peer exchange when resumed. Check restored " +
                        "transfers in Details. Private torrents still use trackers only."))
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button({
                        if (busy) return@Button
                        busy = true
                        scope.launch { refresh(current) }
                    }, place, enabled = !busy) {
                        Text(if (current.blocked) tr("local_peer_exchange_options.use_transfer_settings_next_start",
                            "Use transfer settings next start") else tr("local_peer_exchange_options.block_peer_exchange_next_start",
                            "Block peer exchange next start"))
                    }
                    OutlinedButton({ confirming = false }, place, enabled = !busy) { Text(tr("local_peer_exchange_options.cancel_peer_exchange_change",
                        "Cancel peer exchange change")) }
                }
            }
        }
        if (!confirming) OutlinedButton({
            busy = true
            scope.launch { refresh() }
        }, touch, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_peer_exchange_options.refresh_peer_exchange_settings",
            "Refresh peer exchange settings")) }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
