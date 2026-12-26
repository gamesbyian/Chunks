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

internal const val REMOTE_DELETE_SPACE_TAG = "remote.delete.space"

/** O104: what deleting these files frees on the remote client, and which of its other transfers use the same files. */
internal fun remoteDeleteSpaceLines(space: ClientPayloadOverlap.Space?, client: String): List<String> {
    if (space == null) return listOf("$client did not report what these files hold, so the space this frees is unknown.")
    return buildList {
        val files = if (space.files == 1) "1 file" else "${space.files} files"
        add("$files, about ${Units.bytes(space.received)} on $client." +
            (space.free?.let { " ${Units.bytes(it)} is free there now." } ?: ""))
        if (space.users.isNotEmpty()) {
            val named = space.users.take(3).joinToString { "“$it”" }
            val more = space.users.size - 3
            add("${Units.bytes(space.shared)} of it is also used by $named" + (if (more > 0) " and $more more" else "") +
                ". Chunks will not delete files that another transfer uses. Remove this transfer and keep its files instead.")
        }
        if (!space.complete) add("Some other transfers in this folder could not be compared. " +
            "Chunks checks again before deleting, and deletes nothing if it cannot be sure.")
        add("Links or copies outside $client cannot be seen from here, so less space may be freed.")
    }
}

@Composable
internal fun RemoteDeleteSpace(hash: String, clientLabel: String, client: TorrentClient) {
    var lines by remember(hash, client) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(hash, client) {
        val space = withContext(Dispatchers.IO) { withTimeoutOrNull(30_000) { ClientPayloadOverlap.space(client.payloadInventory, hash) } }
        lines = remoteDeleteSpaceLines(space, clientLabel)
    }
    Text(lines?.joinToString("\n") ?: "Checking what these files hold…", style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag(REMOTE_DELETE_SPACE_TAG).semantics { liveRegion = LiveRegionMode.Polite })
}
