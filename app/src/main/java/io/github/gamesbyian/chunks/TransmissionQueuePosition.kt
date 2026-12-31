package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun TransmissionQueuePosition(
    client: TransmissionClient,
    hash: String,
    connectionGeneration: String,
    ownerCurrent: () -> Boolean
) = key(client, hash, connectionGeneration) {
    val currentOwner = rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    OutlinedButton(
        enabled = !busy,
        modifier = Modifier.heightIn(min = 48.dp),
        onClick = {
            if (busy || !currentOwner.value()) return@OutlinedButton
            busy = true
            status = null
            scope.launch {
                try {
                    val position = client.queuePosition(hash)
                    if (currentOwner.value()) status = position?.let {
                        tr("transmission_queue_position.last_observed_queue_position_this_is_the",
                            "Last observed queue position: {value}. This is the client's full queue order.",
                            it)
                    } ?: tr("transmission_queue_position.the_client_did_not_report_a_queue", "The client did not report a queue position.")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (currentOwner.value()) status = tr("transmission_queue_position.could_not_verify_this_transfers_queue_position",
                        "Could not verify this transfer's queue position.")
                } finally {
                    busy = false
                }
            }
        }
    ) { Text(if (busy) tr("transmission_queue_position.checking_queue_position", "Checking queue position…") else tr("transmission_queue_position.check_queue_position", "Check queue position")) }
    status?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
