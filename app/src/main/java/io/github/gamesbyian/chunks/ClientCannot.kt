package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteBackendKind

/**
 * What a client's own remote interface does not offer, so that a missing control is not mistaken for one that Chunks
 * hides or forgot. This is the one place for these answers; docs/REMOTE-CLIENT-SETTINGS.md records how each was found.
 */
internal object ClientCannot {
    data class Answer(val what: String, val why: String)

    private val portTest = Answer("Test the incoming port from the internet",
        "It has no such test. Test the port from this device instead. Off your home network, that also tests it from outside.")
    private fun alternative(name: String) = Answer("Alternative speed limits",
        "$name has one download and one upload limit. A limit for a chosen time in Chunks does the same.")

    private fun browse(name: String) = Answer("Browse its folders",
        "$name lists no folders. When you add a job, choose a folder its jobs already use, or type one.")

    fun of(kind: RemoteBackendKind): List<Answer> = when (kind) {
        RemoteBackendKind.TRANSMISSION -> listOf(
            browse("Transmission"),
            Answer("Ban one peer", "Transmission takes only a whole blocklist."),
            Answer("Timeouts, request sizes and piece order", "Transmission chooses these itself, except sequential download of one transfer."))
        RemoteBackendKind.QBITTORRENT -> listOf(
            Answer("Browse its folders before version 5", "Only qBittorrent 5 and newer lists its folders."), portTest)
        RemoteBackendKind.DELUGE -> listOf(
            Answer("Ban one peer", "Deluge takes only a whole blocklist, through its Blocklist plugin."),
            Answer("Web seeds", "Deluge does not list or change them, but it uses the ones in a torrent."),
            Answer("Disk cache", "Deluge 2 with libtorrent 2 leaves this to the system and ignores its own cache settings."))
        RemoteBackendKind.RTORRENT -> listOf(
            Answer("A speed limit for one transfer", "rTorrent has only shared limits. A transfer's priority in its Details gives it a larger or smaller share."),
            alternative("rTorrent"),
            Answer("Peer encryption and DHT", "rTorrent takes a new choice but never says which one is set, so Chunks could not confirm a change. " +
                "Set them in rTorrent's own configuration file."),
            Answer("Blocklist", "rTorrent reads a list only from a file on its own device, and version 0.9.8 cannot reliably remove a range again. " +
                "Set it in rTorrent's own configuration file."),
            Answer("Lift a ban", "rTorrent keeps no list of the peers it dropped. It forgets them when it restarts."),
            Answer("Web seeds", "rTorrent does not support them."),
            Answer("Remove a tracker", "rTorrent can only turn one off. Details can do that."),
            portTest)
        RemoteBackendKind.ARIA2 -> listOf(
            browse("aria2"),
            Answer("Delete a job's files", "aria2 removes a job from its list and always keeps the files."),
            Answer("Incoming port, DHT and disk cache", "aria2 reads these only when it starts. It accepts a change while running, but does not apply it."),
            Answer("Ban peers or use a blocklist", "aria2 has neither."),
            Answer("Ask trackers again or check files again", "aria2 has no such request for a running download."),
            Answer("Copy a job to another client, or its files to this device", "aria2 never says whether a torrent is private, so Chunks does not hand it on. aria2 can receive a copied job."),
            Answer("Change the trackers of a download", "aria2 accepts new ones for a running download but never contacts them."),
            alternative("aria2"),
            portTest)
        RemoteBackendKind.BIGLYBT -> listOf(
            browse("BiglyBT's web interface"),
            Answer("Peer limits, peer exchange, DHT and local discovery", "BiglyBT's web interface accepts a change but does not apply it."),
            Answer("Disk cache, timeouts and request sizes", "BiglyBT's web interface does not offer these."),
            Answer("Speed, ratio and idle limits for one transfer", "BiglyBT's web interface accepts them but does not apply them exactly."),
            Answer("Ban one peer", "BiglyBT's web interface takes only a whole blocklist."),
            Answer("Remove a tracker or change web seeds", "BiglyBT's web interface can only add trackers."),
            Answer("Add a job with some files skipped", "BiglyBT's web interface takes no file choices with a new job. Skip files in its Details before it starts."),
            Answer("Rename a folder inside a transfer", "BiglyBT's web interface renames only the folder of the whole transfer and single files."),
            alternative("BiglyBT's web interface"),
            portTest)
    }
}

/** The client settings screen's closed list of [ClientCannot] answers. */
@Composable
internal fun ClientCannotSection(kind: RemoteBackendKind) {
    var open by rememberSaveable(kind) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp).testTag(CLIENT_CANNOT_TAG)) {
            Text(if (open) "Hide what ${RemoteProtocolLabels.kind(kind)} cannot do" else "What ${RemoteProtocolLabels.kind(kind)} cannot do")
        }
        if (open) ClientCannot.of(kind).forEach { answer ->
            Column {
                Text(answer.what, style = MaterialTheme.typography.titleSmall)
                Text(answer.why, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal const val CLIENT_CANNOT_TAG = "chunks.client.cannot"
