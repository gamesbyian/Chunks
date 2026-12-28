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
            latest == null -> "Peer exchange settings unavailable."
            before == null -> ""
            committed && latest.blocked != before.blocked -> "Peer exchange policy saved for the next engine start."
            else -> "Could not confirm the change. Check the current settings before trying again."
        }
    }
    LaunchedEffect(app) { refresh() }
    val touch = Modifier.heightIn(min = 48.dp)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(SettingsRegistry.localPeerExchange.label, Modifier.semantics { heading() })
        Text("Peer exchange (PEX) shares peer addresses with connected peers. Blocking it can make peers harder to find. " +
            "The extension can still appear in handshakes. Other peers can still introduce you.")
        val current = review
        if (current != null) {
            fun label(block: Boolean) = if (block) "blocked" else "use transfer settings"
            Text("Next engine start · ${label(current.blocked)}")
            Text("Running policy at last check · " + (current.runningBlock?.let { label(it) } ?: "engine not running"))
            if (current.runningBlock != null && current.runningBlock != current.blocked)
                Text("The running policy has not changed.")
            if (!confirming) {
                OutlinedButton({ confirming = true; notice = "" }, touch, enabled = !busy) {
                    Text(if (current.blocked) "Review using transfer settings" else "Review blocking peer exchange")
                }
            } else {
                Text("This affects all Local transfers and metadata requests from the next engine start. " +
                    "It does not restart the engine or change DHT or local network discovery.")
                Text(if (!current.blocked) "Saved transfer flags can keep peer exchange off even after you lift the block."
                    else "New transfers can exchange peers. Pending magnets can use peer exchange when resumed. " +
                        "Check restored transfers in Details. Private torrents still use trackers only.")
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button({
                        if (busy) return@Button
                        busy = true
                        scope.launch { refresh(current) }
                    }, place, enabled = !busy) {
                        Text(if (current.blocked) "Use transfer settings next start" else "Block peer exchange next start")
                    }
                    OutlinedButton({ confirming = false }, place, enabled = !busy) { Text("Cancel peer exchange change") }
                }
            }
        }
        if (!confirming) OutlinedButton({
            busy = true
            scope.launch { refresh() }
        }, touch, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh peer exchange settings") }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
