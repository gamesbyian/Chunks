package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardType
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
import io.github.gamesbyian.chunks.rpc.ReviewedQueueClient
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.ReviewedQueueRoster
import io.github.gamesbyian.chunks.rpc.QueueOrderTarget
import io.github.gamesbyian.chunks.rpc.QueuePositionTarget
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ReviewedQueueOrderActions(
    client: ReviewedQueueClient,
    hash: String,
    generation: String,
    enabled: Boolean,
    ownerCurrent: () -> Boolean,
    mayCopy: () -> Boolean = { true },
    local: io.github.gamesbyian.chunks.engine.LocalFolderOwner? = null,
    apply: (ReviewedQueueRoster, QueueOrderTarget) -> Unit
) = key(client, hash, generation, enabled, local) {
    val currentOwner by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var queue by remember { mutableStateOf<ReviewedQueueRoster?>(null) }
    var checking by remember { mutableStateOf(false) }
    var chosenMove by remember { mutableStateOf<QueueOrderTarget?>(null) }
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
                    status = observed.targetProblem(hash, generation, local) ?: when {
                        observed.outsideDownloadOrder(hash) -> "This stopped seed has no download queue position."
                        position == null -> "The transfer is missing from the current queue."
                        !observed.allStopped -> {
                            val blocking = observed.blockingPositions()
                            val positions = blocking.chunked(12).joinToString("\n") { it.joinToString(", ") }
                            "Full client queue · position $position of ${observed.size}. " +
                                "Queue changes require every transfer in this order to be stopped.\n" +
                                "Positions without a confirmed stop (${blocking.size})\n$positions\n" +
                                "Check these jobs in the client, then review the order again."
                        }
                        observed.size < 2 -> "There are no other transfers in this queue."
                        else -> null
                    }
                    if (status == null) queue = observed
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (currentOwner()) status = ("Could not read a complete native queue of up to ${client.queueReviewLimit} transfers. " +
                    "Check that native queueing is enabled and every transfer has a supported identity.")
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
        val target = chosenMove
        val summary = if (reviewed.excludedSeeds == 0)
            "Full client queue · position $position of ${reviewed.size}. All transfers are stopped."
        else "Download queue · position $position of ${reviewed.size}. All transfers are stopped. " +
            "Stopped seeds outside this order · ${reviewed.excludedSeeds}."
        val proposed = target?.let {
            "Move this transfer from position $position to ${reviewed.targetPosition(position, it)}. " +
                "Other transfers keep their relative order."
        }
        val clipboard = rememberInformationClipboard(Triple(reviewed, position, target), sensitive = true) {
            currentOwner() && mayCopy() && queue === reviewed && chosenMove == target
        }
        SelectableInformation(clipboard) {
            Column {
                Text(summary, style = MaterialTheme.typography.bodySmall)
                proposed?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        OutlinedButton(modifier = touch, onClick = {
            clipboard.copy(if (proposed == null) summary else "$summary\n$proposed")
        }) { Text("Copy reviewed queue order") }
        if (target == null) {
            if ((client is TransmissionClient || client is LocalTorrentClient) && reviewed.size > 3) {
                var input by remember(reviewed) { mutableStateOf("") }
                val destination = input.toIntOrNull()?.takeIf { it in 1..reviewed.size && it != position }
                OutlinedTextField(value = input, onValueChange = { value ->
                    if (value.length <= 3 && value.all { it in '0'..'9' }) input = value
                }, singleLine = true, isError = input.isNotEmpty() && destination == null,
                    label = { Text("New position (1 to ${reviewed.size})") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedButton(modifier = touch, enabled = destination != null, onClick = {
                    if (destination != null) chosenMove = QueuePositionTarget(destination)
                }) { Text("Review numbered position") }
            }
            QueueOrderMove.entries.forEach { choice ->
                if (reviewed.targetPosition(position, choice) != position) {
                    OutlinedButton(modifier = touch, onClick = { chosenMove = choice }) {
                        Text(when (choice) {
                            QueueOrderMove.FRONT -> "Move to front…"
                            QueueOrderMove.EARLIER -> "Move one position earlier…"
                            QueueOrderMove.LATER -> "Move one position later…"
                            QueueOrderMove.BACK -> "Move to back…"
                        })
                    }
                }
            }
        } else {
            OutlinedButton(modifier = touch, onClick = {
                queue = null
                chosenMove = null
                if (currentOwner()) apply(reviewed, target)
            }) { Text("Confirm queue move") }
        }
        OutlinedButton(modifier = touch, onClick = { queue = null; chosenMove = null }) { Text("Cancel queue review") }
    }
}
