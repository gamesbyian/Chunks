package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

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
        Text(tr("local_magnet_discovery_prompt.this_magnet_names_a_direct_peer_chunks",
            "This magnet names a direct peer: {peers}. Chunks connects to it to fetch the metadata and pieces, and verifies every " +
            "piece against the torrent's own hashes. It may also find other peers.",
            peers.joinToString(", ")),
            style = MaterialTheme.typography.bodySmall)
    }
    if (!warn) return
    Text(tr("local_magnet_discovery_prompt.this_magnet_has_no_tracker_and_dht",
        "This magnet has no tracker and DHT is off, so Chunks may not find anyone to download from."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error)
    OutlinedButton(
        onClick = onEnable,
        enabled = !applying && !blocked,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
    ) {
        Text(if (opensOptions) tr("local_magnet_discovery_prompt.configure_dht_in_options", "Configure DHT in Options") else if (applying) tr("local_magnet_discovery_prompt.enabling_dht",
            "Enabling DHT…") else
            tr("local_magnet_discovery_prompt.enable_dht_to_help_this_magnet_find", "Enable DHT to help this magnet find peers"))
    }
    Text(tr("local_magnet_discovery_prompt.dht_shares_this_devices_ip_address_with",
        "DHT shares this device's IP address with public DHT nodes."),
        style = MaterialTheme.typography.bodySmall)
}
