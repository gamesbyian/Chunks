package io.github.gamesbyian.chunks

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ReviewedQueueClient
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.ReviewedQueueRoster
import io.github.gamesbyian.chunks.rpc.QueueOrderTarget
import io.github.gamesbyian.chunks.rpc.QueuePositionTarget
import io.github.gamesbyian.chunks.rpc.NumberedQueueClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr
import kotlin.math.roundToInt

internal fun runningQueueNote(running: Int) =
    tr("reviewed_queue_order_actions.not_stopped_a_move_can_let_this",
        "{running} not stopped. A move can let this client start or pause other transfers under its own limits.",
        running)

internal fun queueOrderSummary(queue: ReviewedQueueRoster, position: Int): String {
    val state = if (queue.allStopped) tr("reviewed_queue_order_actions.all_transfers_are_stopped", "All transfers are stopped.") else runningQueueNote(queue.notStopped)
    return if (queue.excludedSeeds == 0) tr("reviewed_queue_order_actions.full_client_queue_position_of",
        "Full client queue · position {position} of {queueCount}. {state}",
        position, queue.size, state)
    else tr("reviewed_queue_order_actions.download_queue_position_of_stopped_seeds_outside",
        "Download queue · position {position} of {queueCount}. {state} {allStopped, select, yes {Stopped seeds} other {Seeds}} " +
        "outside this order · {excludedSeeds}.",
        position, queue.size, state, queue.allStopped, queue.excludedSeeds)
}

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
                        observed.outsideDownloadOrder(hash) -> tr("reviewed_queue_order_actions.this_seed_has_no_download_queue_position",
                            "This seed has no download queue position.")
                        position == null -> tr("reviewed_queue_order_actions.the_transfer_is_missing_from_the_current",
                            "The transfer is missing from the current queue.")
                        observed.size < 2 -> tr("reviewed_queue_order_actions.there_are_no_other_transfers_in_this",
                            "There are no other transfers in this queue.")
                        else -> null
                    }
                    if (status == null) queue = observed
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (currentOwner()) status = (tr("reviewed_queue_order_actions.could_not_read_a_complete_native_queue",
                    "Could not read a complete native queue of up to {queueReviewLimit} transfers. Check that native queueing is " +
                    "enabled and every transfer has a supported identity.",
                    client.queueReviewLimit))
            } finally {
                checking = false
            }
        }
    }) { Text(if (checking) tr("reviewed_queue_order_actions.reading_queue", "Reading queue…") else tr("reviewed_queue_order_actions.review_queue_order", "Review queue order")) }

    status?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    val reviewed = queue
    val position = reviewed?.position(hash)
    if (enabled && reviewed != null && position != null) {
        val target = chosenMove
        val summary = queueOrderSummary(reviewed, position)
        val proposed = target?.let {
            tr("reviewed_queue_order_actions.move_this_transfer_from_position_to_other",
                "Move this transfer from position {position} to {targetPosition}. Other transfers keep their relative order.",
                position, reviewed.targetPosition(position, it))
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
        }) { Text(tr("reviewed_queue_order_actions.copy_reviewed_queue_order", "Copy reviewed queue order")) }
        if (target == null) {
            if (client is NumberedQueueClient) {
                QueueOrderDrag(reviewed, position, currentOwner) { chosenMove = it }
            }
            if (client is NumberedQueueClient && reviewed.size > 3) {
                var input by remember(reviewed) { mutableStateOf("") }
                val destination = input.toIntOrNull()?.takeIf { it in 1..reviewed.size && it != position }
                OutlinedTextField(value = input, onValueChange = { value ->
                    if (value.length <= 3 && value.all { it in '0'..'9' }) input = value
                }, singleLine = true, isError = input.isNotEmpty() && destination == null,
                    label = { Text(tr("reviewed_queue_order_actions.new_position_1_to",
                        "New position (1 to {reviewedCount})",
                        reviewed.size)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedButton(modifier = touch, enabled = destination != null, onClick = {
                    if (destination != null) chosenMove = QueuePositionTarget(destination)
                }) { Text(tr("reviewed_queue_order_actions.review_numbered_position", "Review numbered position")) }
            }
            QueueOrderMove.entries.forEach { choice ->
                if (reviewed.targetPosition(position, choice) != position) {
                    OutlinedButton(modifier = touch, onClick = { chosenMove = choice }) {
                        Text(when (choice) {
                            QueueOrderMove.FRONT -> tr("reviewed_queue_order_actions.move_to_front", "Move to front…")
                            QueueOrderMove.EARLIER -> tr("reviewed_queue_order_actions.move_one_position_earlier",
                                "Move one position earlier…")
                            QueueOrderMove.LATER -> tr("reviewed_queue_order_actions.move_one_position_later", "Move one position later…")
                            QueueOrderMove.BACK -> tr("reviewed_queue_order_actions.move_to_back", "Move to back…")
                        })
                    }
                }
            }
        } else {
            OutlinedButton(modifier = touch, onClick = {
                queue = null
                chosenMove = null
                if (currentOwner()) apply(reviewed, target)
            }) { Text(tr("reviewed_queue_order_actions.confirm_queue_move", "Confirm queue move")) }
        }
        OutlinedButton(modifier = touch, onClick = { queue = null; chosenMove = null }) { Text(tr("reviewed_queue_order_actions.cancel_queue_review",
            "Cancel queue review")) }
    }
}

/** The handle proposes a position in this complete native queue. Only the separate confirmation can send it. */
@Composable
private fun QueueOrderDrag(
    queue: ReviewedQueueRoster,
    position: Int,
    ownerCurrent: () -> Boolean,
    propose: (QueuePositionTarget) -> Unit
) {
    val mayPropose by rememberUpdatedState(ownerCurrent)
    val latestPropose by rememberUpdatedState(propose)
    var distance by remember(queue, position) { mutableFloatStateOf(0f) }
    var proposed by remember(queue, position) { mutableStateOf<Int?>(null) }
    SettingsCard(Modifier.fillMaxWidth()
        .testTag("reviewed-queue-drag")
        .pointerInput(queue, position) {
            val step = 48.dp.toPx()
            detectVerticalDragGestures(
                onDragStart = {
                    distance = 0f
                    proposed = position
                },
                onVerticalDrag = { change, delta ->
                    change.consume()
                    distance = (distance + delta).coerceIn((1 - position) * step, (queue.size - position) * step)
                    proposed = (position + (distance / step).roundToInt()).coerceIn(1, queue.size)
                },
                onDragCancel = { proposed = null },
                onDragEnd = {
                    val target = proposed
                    proposed = null
                    if (target != null && target != position && mayPropose()) latestPropose(QueuePositionTarget(target))
                }
            )
        }) {
        Column(Modifier.heightIn(min = 48.dp).padding(vertical = 6.dp)) {
            GlyphLabel(R.drawable.chunks_glyph_queue,
                tr("reviewed_queue_order_actions.drag_transfer_position", "Drag up or down to move this transfer"))
            Text(if (proposed == null)
                tr("reviewed_queue_order_actions.drag_current_position", "Current position {position} of {count}", position, queue.size)
            else tr("reviewed_queue_order_actions.drag_proposed_position", "Proposed position {position} of {count}", proposed, queue.size),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
