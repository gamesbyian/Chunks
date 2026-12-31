package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Actual entry points to the existing Add flows. The current view subset,
 * last browsed server and remembered-only credentials confer no Add authority.
 * The local route opens its live Add/list surface; the remote route exists
 * only while MainActivity owns an authenticated server session.
 */
@Composable
internal fun CombinedAddActions(
    serverLabel: String?,
    onOpenLocal: () -> Unit,
    onAddToRemoteClient: (() -> Unit)?,
    hasOtherSavedServers: Boolean = false,
    /** Saved palette colours, shown beside the text name; never colour alone. */
    localHue: io.github.gamesbyian.chunks.model.EnvironmentHue? = null,
    serverHue: io.github.gamesbyian.chunks.model.EnvironmentHue? = null,
    /** Never pass raw magnet, document URI or private tracker URLs into the selector. */
    pendingSharedMagnet: Boolean = false,
    /** The shared text source is an HTTPS .torrent URL, not a magnet. */
    pendingSharedLink: Boolean = false,
    pendingSharedTorrent: Boolean = false,
    readingSharedTorrent: Boolean = false,
    sharedTorrentError: String? = null
) {
    val sharedKind = when {
        pendingSharedTorrent -> ".torrent"
        pendingSharedLink -> tr("combined_add_actions.torrent_link", "torrent link")
        pendingSharedMagnet -> tr("common.magnet", "magnet")
        else -> null
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (sharedKind != null) tr("combined_add_actions.choose_a_destination_for_the_shared",
            "Choose a destination for the shared {sharedKind}",
            sharedKind) else tr("combined_add_actions.add_a_download",
            "Add a download"),
            style = MaterialTheme.typography.titleMedium)
        if (sharedKind != null) Text(
            tr("combined_add_actions.a_shared_is_ready_choose_where_to",
                "A shared {sharedKind} is ready. Choose where to review it. Nothing is added until you confirm.",
                sharedKind),
            style = MaterialTheme.typography.bodySmall
        )
        if (readingSharedTorrent) Text(tr("combined_add_actions.checking_the_shared_torrent_on_this_device",
            "Checking the shared .torrent on this device…"),
            style = MaterialTheme.typography.bodySmall)
        if (sharedTorrentError != null) Text(sharedTorrentError,
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        // Always stack exact destinations: full server names (username, host,
        // numbered instance) must never be squeezed into a 412dp two-button
        // row or truncated into a misleading destination identity.
        OutlinedButton(onClick = onOpenLocal, enabled = !readingSharedTorrent,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                contentDescription = if (sharedKind != null) tr("combined_add_actions.review_shared_on_this_device",
                    "Review shared {sharedKind} on this device",
                    sharedKind)
                    else tr("combined_add_actions.add_download_on_this_device", "Add download on this device")
            }) { DestinationLabel(localHue,
                if (sharedKind != null) tr("combined_add_actions.review_on_this_device", "Review on this device") else tr("common.add_on_this_device", "Add on this device")) }
        if (!serverLabel.isNullOrBlank() && onAddToRemoteClient != null) {
            OutlinedButton(onClick = onAddToRemoteClient, enabled = !readingSharedTorrent,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                    contentDescription = if (sharedKind != null) tr("combined_add_actions.review_shared_on",
                        "Review shared {sharedKind} on {serverLabel}",
                        sharedKind, serverLabel)
                        else tr("combined_add_actions.add_download_on", "Add download on {serverLabel}", serverLabel)
                }) { DestinationLabel(serverHue,
                    if (sharedKind != null) tr("combined_add_actions.review_on", "Review on {serverLabel}", serverLabel) else tr("combined_add_actions.add_on",
                        "Add on {serverLabel}",
                        serverLabel)) }
        }
        if (hasOtherSavedServers) Text(
            tr("combined_add_actions.other_saved_remote_clients_need_their_own",
                "Other saved remote clients need their own connection before adding."),
            style = MaterialTheme.typography.bodySmall
        )
        if (onAddToRemoteClient != null || hasOtherSavedServers) Text(
            tr("combined_add_actions.choosing_which_downloads_to_view_never_changes",
                "Choosing which downloads to view never changes the Add destination."),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun DestinationLabel(hue: io.github.gamesbyian.chunks.model.EnvironmentHue?, text: String) {
    androidx.compose.foundation.layout.Row(
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (hue != null) EnvironmentDot(hue)
        Text(text)
    }
}
