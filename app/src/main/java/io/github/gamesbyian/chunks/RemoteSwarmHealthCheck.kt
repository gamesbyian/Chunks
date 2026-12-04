package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * F08.11 for a client whose list read carries no swarm counts (rTorrent): one read-only read of the exact
 * transfer's swarm counts, only when the person asks, off the main thread, through the same signed-in client.
 */
@Composable
internal fun RemoteSwarmHealthCheck(hash: String, clientLabel: String, current: Boolean, client: TorrentClient) {
    var request by remember(hash, client, current) { mutableIntStateOf(0) }
    var reading by remember(hash, client, current) { mutableStateOf(false) }
    var facts by remember(hash, client, current) { mutableStateOf<SwarmHealthFacts?>(null) }
    var readAt by remember(hash, client, current) { mutableStateOf<Long?>(null) }
    var problem by remember(hash, client, current) { mutableStateOf<String?>(null) }
    LaunchedEffect(hash, client, current, request) {
        if (!current || request == 0) return@LaunchedEffect
        reading = true
        var failure: String? = null
        val read = withContext(Dispatchers.IO) {
            try { client.swarmHealth(hash) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) { failure = RemoteProtocolConnect.explain(error); null }
        }
        facts = read
        readAt = if (read != null) System.currentTimeMillis() else null
        problem = when {
            read != null -> null
            failure != null -> "Swarm counts could not be read: $failure"
            else -> "$clientLabel does not report swarm counts."
        }
        reading = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { request++ }, enabled = current && !reading,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_SWARM_HEALTH)) {
            Text(if (facts == null) "Check swarm" else "Check swarm again")
        }
        val lines = when {
            reading -> listOf("Reading swarm counts on $clientLabel…")
            problem != null -> listOf(problem!!)
            else -> facts?.let { swarmHealthLines(it, current = true, observedAtMillis = readAt) }.orEmpty()
        }
        if (lines.isNotEmpty()) Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
