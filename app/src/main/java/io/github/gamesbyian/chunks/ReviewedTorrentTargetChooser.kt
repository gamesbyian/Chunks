package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * An already verified local .torrent draft may be redirected to an authenticated
 * server's separately privacy-gated Add REVIEW. This control never calls either
 * torrent engine, sends a network request, or touches downloaded payload files.
 * The parent must only enable it for a currently connected remote profile.
 */
@Composable
internal fun ReviewedTorrentTargetChooser(
    verifiedTorrentBytes: ByteArray,
    enabled: Boolean,
    onPrepareRemoteReview: (ByteArray) -> Unit,
    localPlaceAvailable: Boolean = true
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("reviewed_torrent_target_chooser.choose_where_to_add_this_torrent", "Choose where to add this .torrent"),
                style = MaterialTheme.typography.titleSmall)
            Text(tr("reviewed_torrent_target_chooser.you_can_use_the_local_device_destination",
                "{localPlaceAvailable, select, yes {You can use the local device destination below, or prepare this exact } other " +
                "{The local download location is unavailable. You can prepare this exact }}verified .torrent for the connected " +
                "rTorrent client. The remote client will download its own payload: no downloaded files move. Original tracker URLs " +
                "may contain private passkeys. Nothing is sent until you confirm the remote Add.",
                localPlaceAvailable),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = { onPrepareRemoteReview(verifiedTorrentBytes.copyOf()) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(tr("reviewed_torrent_target_chooser.review_torrent_on_connected_remote_client",
                "Review .torrent on connected remote client")) }
        }
    }
}
