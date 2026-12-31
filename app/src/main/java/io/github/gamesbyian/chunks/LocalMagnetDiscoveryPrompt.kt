package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * A contextual route to the DHT switch in Options, only when
 * a trackerless magnet needs discovery. Never silently changes network
 * privacy, starts a torrent, or equates DHT enablement with peer availability.
 */
@Composable
internal fun LocalMagnetDiscoveryPrompt(
    magnet: String,
    dhtEnabled: Boolean,
    applying: Boolean,
    blocked: Boolean,
    onEnable: () -> Unit,
    /** Root Add opens the same DHT control in Options instead of mutating here. */
    opensOptions: Boolean = false
) {
    val (peers, warn) = remember(magnet, dhtEnabled) { LocalMagnetDiscoveryAdvice.inspect(magnet, dhtEnabled) }
    if (peers.isNotEmpty()) {
        Text("This magnet names a direct peer: " + peers.joinToString(", ") + ". Chunks " +
            "connects to it to fetch the metadata and pieces, and verifies every piece " +
            "against the torrent's own hashes. It may also find other peers.",
            style = MaterialTheme.typography.bodySmall)
    }
    if (!warn) return
    Text("This magnet has no tracker and DHT is off, so Chunks may not find anyone to download from.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error)
    OutlinedButton(
        onClick = onEnable,
        enabled = !applying && !blocked,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
    ) {
        Text(if (opensOptions) "Configure DHT in Options" else if (applying) "Enabling DHT…" else
            "Enable DHT to help this magnet find peers")
    }
    Text("DHT shares this device's IP address with public DHT nodes.",
        style = MaterialTheme.typography.bodySmall)
}
