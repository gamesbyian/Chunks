package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rpc.Aria2QueueMove
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.Aria2WaitingQueue
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.github.gamesbyian.chunks.l10n.tr

private val ariaQueueWriteLock = Mutex()

@Composable
internal fun ReviewedAria2Queue(client: Aria2Rpc, original: Aria2Rpc.QueueReview, authorized: () -> Boolean) = key(original) {
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val parentCurrent by rememberUpdatedState(authorized)
    val scope = rememberCoroutineScope()
    val attached = remember { AtomicBoolean(true) }
    val generation = remember { UUID.randomUUID().toString() }
    val receipts = ProtocolOperationReceipts.owner
    var review by remember { mutableStateOf<Aria2Rpc.QueueReview?>(original) }
    var page by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<Aria2WaitingQueue.Row?>(null) }
    var comparison by remember { mutableStateOf<QueueMoveComparison<Aria2WaitingQueue>?>(null) }
    var planned by remember { mutableStateOf<Int?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val unresolved = receipts.checkable(client.queueScope).isNotEmpty()
    val touch = Modifier.heightIn(min = 48.dp)
    fun current() = attached.get() && parentCurrent() && lifecycle.currentState == Lifecycle.State.RESUMED

    DisposableEffect(app) {
        ProtocolOperationReceipts.install(app)
        onDispose { attached.set(false) }
    }

    fun apply(currentReview: Aria2Rpc.QueueReview, row: Aria2WaitingQueue.Row, move: Int) {
        val hash = row.torrent?.infoHash ?: return
        if (busy || !current() || review !== currentReview || unresolved) return
        busy = true
        review = null
        selected = null
        planned = null
        status = null
        scope.launch {
            try {
                ariaQueueWriteLock.withLock {
                    if (!current() || receipts.checkable(client.queueScope).isNotEmpty()) return@withLock
                    val ticket = receipts.begin(ProtocolOperationReceiptOwner.Key(client.queueScope, hash), generation,
                        ProtocolOperationKind.QUEUE_ORDER)
                    if (ticket == null) {
                        status = tr("reviewed_aria2_queue.the_previous_request_needs_a_current_queue",
                            "The previous request needs a current queue check.")
                        return@withLock
                    }
                    try {
                        comparison = QueueMoveComparison(ticket, currentReview.binding, currentReview.session,
                            currentReview.roster, currentReview.roster.moved(row, move),
                            currentReview.roster.rows.indexOf(row) + 1, move)
                        val outcome = withTimeout(55_000) {
                            withContext(ClientOperationWriteBoundary {
                                check(current() && receipts.possibleWrite(ticket))
                            }) { client.moveInWaitingQueue(currentReview, row, move) }
                        }
                        receipts.complete(ticket, outcome)
                        status = when (outcome) {
                            is ClientOperationOutcome.Verified -> tr("reviewed_aria2_queue.new_aria2_queue_order_confirmed",
                                "New aria2 queue order confirmed.")
                            is ClientOperationOutcome.Refused -> outcome.reason
                            is ClientOperationOutcome.Uncertain, is ClientOperationOutcome.Pending ->
                                tr("reviewed_aria2_queue.the_aria2_queue_move_could_not_be",
                                    "The aria2 queue move could not be confirmed. Read the current order before choosing another " +
                                    "move.")
                        }
                    } catch (_: TimeoutCancellationException) {
                        status = tr("reviewed_aria2_queue.aria2_did_not_confirm_the_result_read",
                            "aria2 did not confirm the result. Read the current order before choosing another move.")
                    } finally {
                        receipts.cancel(ticket)
                        if (receipts.checkable(client.queueScope).none { it.ticket === ticket }) comparison = null
                    }
                }
            } finally { busy = false }
        }
    }

    fun refresh(reconcile: Boolean) {
        if (busy || !current()) return
        busy = true
        review = null
        status = null
        page = 0
        scope.launch {
            try {
                val updated = client.reviewQueue()
                if (!current()) return@launch
                if (reconcile) {
                    val inventory = client.inspect()
                    if (!current()) return@launch
                    val pending = receipts.checkable(client.queueScope)
                    val report = pending.singleOrNull()?.let {
                        comparison?.describe(it.ticket, updated.binding, updated.session, updated.roster)
                    }
                    pending.forEach { record ->
                        val present = inventory.torrents.any { it.infoHash == record.ticket.key.hash }
                        receipts.reconcile(record.ticket, present)
                    }
                    val cleared = receipts.checkable(client.queueScope).isEmpty()
                    status = queueRecoveryNotice(report, cleared)
                    if (cleared) comparison = null
                }
                review = updated
            } catch (_: java.io.IOException) {
                status = tr("reviewed_aria2_queue.could_not_confirm_the_current_complete_aria2",
                    "Could not confirm the current complete aria2 waiting queue.")
            } catch (_: TimeoutCancellationException) {
                status = tr("reviewed_aria2_queue.aria2_did_not_answer_before_the_queue",
                    "aria2 did not answer before the queue check timed out.")
            } finally { busy = false }
        }
    }

    status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (unresolved) Text(tr("reviewed_aria2_queue.an_earlier_move_still_needs_a_read",
        "An earlier move still needs a read-only check of this waiting queue."))
    if (busy) Text(tr("reviewed_aria2_queue.checking_the_aria2_queue", "Checking the aria2 queue…"), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val checked = review
    val roster = checked?.roster
    val row = selected
    val move = planned
    if (checked != null && roster != null && !busy) {
        if (row == null) {
            QueueFinder(remember(checked) { roster.rows.map {
                listOfNotNull(it.torrent?.name, it.torrent?.infoHash, it.gid).joinToString(" ")
            } }, tr("reviewed_aria2_queue.find_by_name_hash_or_gid", "Find by name, hash or GID")) { page = it }
            val displayedPage = page
            val first = displayedPage * 8
            val shown = roster.rows.drop(first).take(8)
            val report = buildList {
                add(tr("reviewed_aria2_queue.aria2_waiting_queue_jobs", "aria2 waiting queue · {rowsCount} jobs", roster.rows.size))
                if (roster.activeCount > 0) add(if (roster.allActiveVerifiedSeeds)
                    tr("reviewed_aria2_queue.active_seeds_outside_this_order",
                        "Active seeds outside this order · {activeCount}",
                        roster.activeCount) else tr("reviewed_aria2_queue.active_jobs",
                        "Active jobs · {activeCount}",
                        roster.activeCount))
                if (roster.rows.isNotEmpty() && !roster.mayChange) {
                    add(tr("reviewed_aria2_queue.queue_moves_need_at_least_two_waiting",
                        "Queue moves need at least two waiting jobs and a confirmed list of active jobs."))
                }
                shown.forEachIndexed { index, job ->
                    add("${first + index + 1} · ${job.torrent?.name?.takeIf { it.none(Char::isISOControl) } ?: tr("reviewed_aria2_queue.other_download",
                        "Other download")}")
                    add(tr("reviewed_aria2_queue.paused_gid",
                        "{state, select, yes {Paused} other {Waiting}} · GID {gid}",
                        job.state == Aria2Rpc.State.PAUSED, job.gid))
                }
            }.joinToString("\n")
            val clipboard = rememberInformationClipboard(checked to displayedPage, sensitive = true) {
                current() && review === checked && selected == null && page == displayedPage && !busy
            }
            SelectableInformation(clipboard) { Text(report) }
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = touch) { Text(tr("reviewed_aria2_queue.copy_displayed_aria2_queue",
                "Copy displayed aria2 queue")) }
            if (roster.mayChange && !unresolved) shown.forEachIndexed { index, job ->
                if (job.torrent != null) OutlinedButton(onClick = { selected = job }, modifier = touch) {
                    Text(tr("reviewed_aria2_queue.review_move_for_position", "Review move for position {first}", first + index + 1))
                }
            }
            if (roster.rows.size > 8) ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { page-- }, enabled = page > 0, modifier = place) { Text(tr("reviewed_aria2_queue.previous_waiting_jobs",
                    "Previous waiting jobs")) }
                OutlinedButton(onClick = { page++ }, enabled = first + shown.size < roster.rows.size, modifier = place) {
                    Text(tr("reviewed_aria2_queue.next_waiting_jobs", "Next waiting jobs"))
                }
            }
        } else {
            val position = roster.rows.indexOf(row) + 1
            Text(requireNotNull(row.torrent).name)
            Text(tr("reviewed_aria2_queue.bittorrent_info_hash", "BitTorrent info hash · {infoHash}", row.torrent.infoHash))
            Text(tr("reviewed_aria2_queue.aria2_gid", "aria2 GID · {gid}", row.gid))
            if (move == null) {
                Aria2QueueMove.entries.forEach { direction ->
                    roster.target(position, direction)?.let { target ->
                        OutlinedButton(onClick = { planned = target }, modifier = touch) { Text(direction.label) }
                    }
                }
                QueueDestination(position, roster.rows.size) { planned = it }
                RelativeQueueDestination(position, remember(checked) { roster.rows.map { job ->
                    val name = job.torrent?.name?.takeIf { it.none(Char::isISOControl) } ?: tr("reviewed_aria2_queue.other_download",
                        "Other download")
                    listOfNotNull(name, job.torrent?.infoHash, "GID ${job.gid}").joinToString(" · ")
                } }) { planned = it }
            } else {
                Text(tr("reviewed_aria2_queue.move_this_torrent_from_position_to_all",
                    "Move this torrent from position {position} to {move}. All other waiting jobs keep their relative order.",
                    position, move))
                val expected = roster.moved(row, move)
                expected.rows.getOrNull(move - 2)?.let { Text(tr("reviewed_aria2_queue.after_gid", "After GID {gid}", it.gid)) }
                expected.rows.getOrNull(move)?.let { Text(tr("reviewed_aria2_queue.before_gid", "Before GID {gid}", it.gid)) }
                if (roster.activeCount > 0) Text(if (roster.allActiveVerifiedSeeds) tr("reviewed_aria2_queue.the_active_seeds_will_continue_seeding",
                    "The {activeCount} active seeds will continue seeding.",
                    roster.activeCount)
                    else tr("reviewed_aria2_queue.the_active_jobs_keep_running_and_have",
                        "The {activeCount} active jobs keep running and have no place in this order.",
                        roster.activeCount))
                if (roster.startsByItself) Text(tr("reviewed_aria2_queue.aria2_starts_waiting_jobs_from_the_front",
                    "aria2 starts waiting jobs from the front as places become free, so this changes which starts next."))
                OutlinedButton(onClick = { apply(checked, row, move) }, enabled = !unresolved, modifier = touch) {
                    Text(tr("reviewed_aria2_queue.confirm_aria2_queue_move", "Confirm aria2 queue move"))
                }
            }
            OutlinedButton(onClick = { selected = null; planned = null }, modifier = touch) { Text(tr("common.cancel_queue_move",
                "Cancel queue move")) }
        }
    }
    if (!busy && selected == null) OutlinedButton(onClick = { refresh(unresolved) }, modifier = touch) {
        Text(if (unresolved) tr("reviewed_aria2_queue.check_current_aria2_waiting_order", "Check current aria2 waiting order") else tr("reviewed_aria2_queue.refresh_aria2_queue", "Refresh aria2 queue"))
    }
}
