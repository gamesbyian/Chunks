package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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
                        status = "The previous request needs a current queue check."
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
                            is ClientOperationOutcome.Verified -> "New aria2 queue order confirmed."
                            is ClientOperationOutcome.Refused -> outcome.reason
                            is ClientOperationOutcome.Uncertain, is ClientOperationOutcome.Pending ->
                                "The aria2 queue move could not be confirmed. Read the current order before choosing another move."
                        }
                    } catch (_: TimeoutCancellationException) {
                        status = "aria2 did not confirm the result. Read the current order before choosing another move."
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
                status = "Could not confirm the current complete aria2 waiting queue."
            } catch (_: TimeoutCancellationException) {
                status = "aria2 did not answer before the queue check timed out."
            } finally { busy = false }
        }
    }

    status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (unresolved) Text("An earlier move still needs a read-only check of this waiting queue.")
    if (busy) Text("Checking the aria2 queue…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val checked = review
    val roster = checked?.roster
    val row = selected
    val move = planned
    if (checked != null && roster != null && !busy) {
        if (row == null) {
            QueueFinder(remember(checked) { roster.rows.map {
                listOfNotNull(it.torrent?.name, it.torrent?.infoHash, it.gid).joinToString(" ")
            } }, "Find by name, hash or GID") { page = it }
            val displayedPage = page
            val first = displayedPage * 8
            val shown = roster.rows.drop(first).take(8)
            val report = buildList {
                add("aria2 waiting queue · ${roster.rows.size} jobs")
                if (roster.activeCount > 0) add(if (roster.allActiveVerifiedSeeds)
                    "Active seeds outside this order · ${roster.activeCount}" else "Active jobs · ${roster.activeCount}")
                if (roster.rows.isNotEmpty() && !roster.mayChange) {
                    add("Queue moves need at least two waiting jobs and a confirmed list of active jobs.")
                }
                shown.forEachIndexed { index, job ->
                    add("${first + index + 1} · ${job.torrent?.name?.takeIf { it.none(Char::isISOControl) } ?: "Other download"}")
                    add("${if (job.state == Aria2Rpc.State.PAUSED) "Paused" else "Waiting"} · GID ${job.gid}")
                }
            }.joinToString("\n")
            val clipboard = rememberInformationClipboard(checked to displayedPage, sensitive = true) {
                current() && review === checked && selected == null && page == displayedPage && !busy
            }
            SelectableInformation(clipboard) { Text(report) }
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = touch) { Text("Copy displayed aria2 queue") }
            if (roster.mayChange && !unresolved) shown.forEachIndexed { index, job ->
                if (job.torrent != null) OutlinedButton(onClick = { selected = job }, modifier = touch) {
                    Text("Review move for position ${first + index + 1}")
                }
            }
            if (roster.rows.size > 8) FlowRow {
                OutlinedButton(onClick = { page-- }, enabled = page > 0, modifier = touch) { Text("Previous waiting jobs") }
                OutlinedButton(onClick = { page++ }, enabled = first + shown.size < roster.rows.size, modifier = touch) {
                    Text("Next waiting jobs")
                }
            }
        } else {
            val position = roster.rows.indexOf(row) + 1
            Text(requireNotNull(row.torrent).name)
            Text("BitTorrent info hash · ${row.torrent.infoHash}")
            Text("aria2 GID · ${row.gid}")
            if (move == null) {
                Aria2QueueMove.entries.forEach { direction ->
                    roster.target(position, direction)?.let { target ->
                        OutlinedButton(onClick = { planned = target }, modifier = touch) { Text(direction.label) }
                    }
                }
                QueueDestination(position, roster.rows.size) { planned = it }
                RelativeQueueDestination(position, remember(checked) { roster.rows.map { job ->
                    val name = job.torrent?.name?.takeIf { it.none(Char::isISOControl) } ?: "Other download"
                    listOfNotNull(name, job.torrent?.infoHash, "GID ${job.gid}").joinToString(" · ")
                } }) { planned = it }
            } else {
                Text("Move this torrent from position $position to $move. " +
                    "All other waiting jobs keep their relative order.")
                val expected = roster.moved(row, move)
                expected.rows.getOrNull(move - 2)?.let { Text("After GID ${it.gid}") }
                expected.rows.getOrNull(move)?.let { Text("Before GID ${it.gid}") }
                if (roster.activeCount > 0) Text(if (roster.allActiveVerifiedSeeds) "The ${roster.activeCount} active seeds will continue seeding."
                    else "The ${roster.activeCount} active jobs keep running and have no place in this order.")
                if (roster.startsByItself) Text("aria2 starts waiting jobs from the front as places become free, so this changes which starts next.")
                OutlinedButton(onClick = { apply(checked, row, move) }, enabled = !unresolved, modifier = touch) {
                    Text("Confirm aria2 queue move")
                }
            }
            OutlinedButton(onClick = { selected = null; planned = null }, modifier = touch) { Text("Cancel queue move") }
        }
    }
    if (!busy && selected == null) OutlinedButton(onClick = { refresh(unresolved) }, modifier = touch) {
        Text(if (unresolved) "Check current aria2 waiting order" else "Refresh aria2 queue")
    }
}
