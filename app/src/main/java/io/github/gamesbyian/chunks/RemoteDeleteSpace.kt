package io.github.gamesbyian.chunks

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.ClientPayloadOverlap
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

internal const val REMOTE_DELETE_SPACE_TAG = "remote.delete.space"

/** O104: what deleting these files frees on the remote client, and which of its other transfers use the same files. */
internal fun remoteDeleteSpaceLines(space: ClientPayloadOverlap.Space?, client: String): List<String> {
    if (space == null) return listOf(tr("remote_delete_space.did_not_report_what_these_files_hold",
        "{client} did not report what these files hold, so the space this frees is unknown.",
        client))
    return buildList {
        val files = if (space.files == 1) tr("remote_delete_space.1_file", "1 file") else tr("remote_delete_space.files", "{files} files", space.files)
        add(tr("remote_delete_space.about_on",
            "{files}, about {received} on {client}.{free}",
            files, Units.bytes(space.received), client, (space.free?.let { tr("remote_delete_space.is_free_there_now", " {value} is free there now.", Units.bytes(it)) } ?: "")))
        if (space.users.isNotEmpty()) {
            val named = space.users.take(3).joinToString { "“$it”" }
            val more = space.users.size - 3
            add(tr("remote_delete_space.of_it_is_also_used_by_chunks",
                "{shared} of it is also used by {named}{detail}. Chunks will not delete files that another transfer uses. Remove this " +
                "transfer and keep its files instead.",
                Units.bytes(space.shared), named, (if (more > 0) tr("remote_delete_space.and_more",
                " and {more} more",
                more) else "")))
        }
        if (!space.complete) add(tr("remote_delete_space.some_other_transfers_in_this_folder_could",
            "Some other transfers in this folder could not be compared. Chunks checks again before deleting, and deletes nothing if " +
            "it cannot be sure."))
        add(tr("remote_delete_space.links_or_copies_outside_cannot_be_seen",
            "Links or copies outside {client} cannot be seen from here, so less space may be freed.",
            client))
    }
}

@Composable
internal fun RemoteDeleteSpace(hash: String, clientLabel: String, client: TorrentClient) {
    var lines by remember(hash, client) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(hash, client) {
        val space = withContext(Dispatchers.IO) { withTimeoutOrNull(30_000) { ClientPayloadOverlap.space(client.payloadInventory, hash) } }
        lines = remoteDeleteSpaceLines(space, clientLabel)
    }
    Text(lines?.joinToString("\n") ?: tr("remote_delete_space.checking_what_these_files_hold", "Checking what these files hold…"), style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag(REMOTE_DELETE_SPACE_TAG).semantics { liveRegion = LiveRegionMode.Polite })
}
