package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemotePeerDirections
import io.github.gamesbyian.chunks.model.remotePeerDirectionLines
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * F08.07 for a typed remote client: one read-only peer-direction read of the exact transfer, only when the person
 * asks, off the main thread, through the same signed-in client. It changes nothing and contacts no one else.
 */
@Composable
internal fun RemotePeerDirectionsCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) {
    var request by remember(hash, client, current) { mutableIntStateOf(0) }
    var observedRequest by remember(hash, client, current) { mutableIntStateOf(0) }
    var reading by remember(hash, client, current) { mutableStateOf(false) }
    var facts by remember(hash, client, current) { mutableStateOf<RemotePeerDirections?>(null) }
    var problem by remember(hash, client, current) { mutableStateOf<String?>(null) }
    val requested = request
    LaunchedEffect(hash, client, current, requested) {
        if (!current || requested == 0) return@LaunchedEffect
        reading = true
        var failure: String? = null
        val read = withContext(Dispatchers.IO) {
            try { client.peerDirections(hash) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) { failure = RemoteProtocolConnect.explain(error); null }
        }
        facts = read
        problem = when {
            read != null -> null
            failure != null -> "Incoming connections could not be read: $failure"
            else -> "$clientLabel does not report peer direction."
        }
        observedRequest = requested
        reading = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { request++ }, enabled = current && !reading,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_PEER_DIRECTIONS)) {
            Text(if (facts == null) "Check incoming connections" else "Check incoming connections again")
        }
        val lines = when {
            reading -> listOf("Reading peer connections on $clientLabel…")
            problem != null -> listOf(problem!!)
            else -> facts?.let { remotePeerDirectionLines(it, clientLabel) }.orEmpty()
        }
        val reviewed = current && !reading && requested == observedRequest && facts != null
        ReviewedDetailLines(lines, if (reviewed) copyOwner else null, requested, "Copy connection check") {
            request == requested && observedRequest == requested && !reading
        }
    }
}
