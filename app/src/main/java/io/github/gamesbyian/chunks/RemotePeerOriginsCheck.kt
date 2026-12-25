package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.peerOriginLines
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The read-only peer checks that this client can answer, each only when the person asks. */
@Composable
internal fun RemotePeerChecks(hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null) {
    if (client.reportsPeerDirections) RemotePeerDirectionsCheck(hash, clientLabel, current, client, copyOwner)
    if (client.reportsPeerOrigins) RemotePeerOriginsCheck(hash, clientLabel, current, client, copyOwner)
}

/** F08.11: how this transfer's peers were found, the client's DHT nodes and the bytes that passed a hash check. */
@Composable
internal fun RemotePeerOriginsCheck(hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null) {
    val scope = rememberCoroutineScope()
    var reading by remember(hash, client, current) { mutableStateOf(false) }
    var lines by remember(hash, client, current) { mutableStateOf(emptyList<String>()) }
    var reviewed by remember(hash, client, current) { mutableStateOf(false) }
    var reads by remember(hash, client, current) { mutableStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(enabled = current && !reading, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
            reading = true
            reviewed = false
            lines = listOf("Reading peer sources on $clientLabel…")
            scope.launch {
                try {
                    val facts = withContext(Dispatchers.IO) { client.peerOrigins(hash) }?.takeIf { it.reportsAnything }
                    lines = facts?.let { peerOriginLines(it, clientLabel) + "Observed ${outcomeTime(System.currentTimeMillis())}." }
                        ?: listOf("$clientLabel does not report peer sources.")
                    reviewed = facts != null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    lines = listOf("Peer sources could not be read: ${RemoteProtocolConnect.explain(error)}")
                } finally {
                    reads++
                    reading = false
                }
            }
        }) { Text("Check peer sources and verified data") }
        val shown = reads
        ReviewedDetailLines(lines, copyOwner.takeIf { reviewed && current && !reading }, shown, "Copy peer source check") { shown == reads && !reading }
    }
}
