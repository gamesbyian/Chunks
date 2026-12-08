package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import io.github.gamesbyian.chunks.rpc.TransmissionQueueMove
import io.github.gamesbyian.chunks.rpc.TransmissionQueueRoster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun TransmissionQueueOrderActions(
    client: TransmissionClient,
    hash: String,
    generation: String,
    enabled: Boolean,
    ownerCurrent: () -> Boolean,
    apply: (TransmissionQueueRoster, TransmissionQueueMove) -> Unit
) = key(client, hash, generation, enabled) {
    val currentOwner by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var queue by remember { mutableStateOf<TransmissionQueueRoster?>(null) }
    var checking by remember { mutableStateOf(false) }
    var chosenMove by remember { mutableStateOf<TransmissionQueueMove?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val touch = Modifier.heightIn(min = 48.dp)

    OutlinedButton(enabled = enabled && !checking, modifier = touch, onClick = {
        if (!currentOwner() || checking) return@OutlinedButton
        checking = true
        queue = null
        chosenMove = null
        status = null
        scope.launch {
            try {
                val observed = client.queueRoster()
                if (currentOwner()) {
                    val position = observed.position(hash)
                    status = when {
                        position == null -> "The transfer is missing from the current queue."
                        !observed.allStopped -> "Queue changes require every transfer on this client to be stopped."
                        observed.size < 2 -> "There are no other transfers in this queue."
                        else -> null
                    }
                    if (status == null) queue = observed
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (currentOwner()) status = "Could not read a complete queue of up to ${TransmissionQueueRoster.MAX_ROWS} transfers."
            } finally {
                checking = false
            }
        }
    }) { Text(if (checking) "Reading queue…" else "Review queue order") }

    status?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    val reviewed = queue
    val position = reviewed?.position(hash)
    if (enabled && reviewed != null && position != null) {
        Text("Full client queue · position $position of ${reviewed.size}. All transfers are stopped.",
            style = MaterialTheme.typography.bodySmall)
        val target = chosenMove
        if (target == null) {
            TransmissionQueueMove.entries.forEach { choice ->
                if (reviewed.targetPosition(position, choice) != position) {
                    OutlinedButton(modifier = touch, onClick = { chosenMove = choice }) {
                        Text(when (choice) {
                            TransmissionQueueMove.FRONT -> "Move to front…"
                            TransmissionQueueMove.EARLIER -> "Move one position earlier…"
                            TransmissionQueueMove.LATER -> "Move one position later…"
                            TransmissionQueueMove.BACK -> "Move to back…"
                        })
                    }
                }
            }
        } else {
            Text("Move this transfer from position $position to ${reviewed.targetPosition(position, target)}. " +
                "Other transfers keep their relative order.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(modifier = touch, onClick = {
                queue = null
                chosenMove = null
                if (currentOwner()) apply(reviewed, target)
            }) { Text("Confirm queue move") }
        }
        OutlinedButton(modifier = touch, onClick = { queue = null; chosenMove = null }) { Text("Cancel queue review") }
    }
}
