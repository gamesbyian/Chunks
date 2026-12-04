package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * Bundled offline help (REMOTE-INTEGRATIONS-AND-PREFERENCES F14.12). Plain text that ships with
 * the app: reading it makes no request. Each topic describes behaviour that exists today.
 */
internal object OfflineHelp {
    data class Topic(val title: String, val body: String)

    val topics = listOf(
        Topic("Adding a transfer",
            "Tap Add and give a magnet link, a .torrent file or a link to one. Before anything is added you " +
                "review which client receives it, the folder (Place) it saves to, and whether it starts. Nothing " +
                "downloads unless you choose to start it."),
        Topic("This device and remote clients",
            "This device runs its own torrent engine. A remote client is a BitTorrent program on another " +
                "computer or seedbox (rTorrent, qBittorrent, Transmission or Deluge) that Chunks controls over " +
                "HTTPS after you sign in. Transfers shows both together, each labelled with where it runs."),
        Topic("Checking and repairing a stopped transfer",
            "Open a stopped transfer's details. Recheck files reads what is already on this device and recounts " +
                "verified pieces without downloading. If you moved the transfer's folder with another app, Find " +
                "moved files looks for it in Chunks' download folders. After you confirm, Chunks points the transfer " +
                "at that folder without moving any file and checks every piece."),
        Topic("Running low on storage",
            "Options → Downloads & storage has an optional low-storage hold, off until you turn it on. When free " +
                "space falls below the level you choose, Chunks pauses incomplete downloads on this device. Transfers " +
                "that are sharing keep sharing, and nothing resumes by itself."),
        Topic("Discover",
            "Discovery is off until you enable it. Searches and feed refreshes happen only when you tap them. " +
                "Background feed checks are a separate choice; they only count new items for a notification and " +
                "never add a transfer. Turning Discovery off stops all of it."),
        Topic("Plex-friendly names",
            "In a transfer's file list, Check names for Plex suggests the smallest name changes that Plex's naming " +
                "guide describes. It is a preview only: nothing is renamed, and renaming a transfer inside Chunks " +
                "does not change what Plex sees."),
        Topic("Moving to another phone",
            "Connections → More offline tools → Export setup shares each saved client's type, name and HTTPS " +
                "address. Usernames and passwords are never included; after Import setup you sign in to each " +
                "client yourself."),
        Topic("Privacy",
            "Remote client passwords are encrypted and kept on this device unless you opt out of remembering " +
                "them. The diagnostic summary in About contains only counts and switches, never transfer names, " +
                "files, trackers or accounts, and is copied only when you tap Copy.")
    )
}

@Composable
internal fun OfflineHelpPanel() {
    var open by rememberSaveable { mutableStateOf(false) }
    var topic by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { open = !open },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TAG)
                .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }
        ) { Text(if (open) "Hide help" else "Help on this device") }
        if (open) OfflineHelp.topics.forEach { item ->
            val expanded = topic == item.title
            OutlinedButton(onClick = { topic = if (expanded) null else item.title },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.topic")
                    .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            ) { Text(item.title) }
            if (expanded) Text(item.body, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("$TAG.body"))
        }
    }
}

private const val TAG = "chunks.options.offline_help"
