package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberBroadChangeGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.Aria2QueueMove
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtQueueMove
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.ReviewedQueueClient
import io.github.gamesbyian.chunks.rpc.ReviewedQueueRoster
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.delugeQueueOrderVersions
import io.github.gamesbyian.chunks.rpc.receiptHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class BatchQueueEdge(private val labelMessage: Message) { FRONT(message("combined_batch_queue.front", "front")), BACK(message("combined_batch_queue.back", "back"));
    val label: String get() = labelMessage.text }

/** What one queue change needs besides the reviewed order itself. */
internal class BatchQueueAuthority(val receipts: ProtocolOperationReceiptOwner, val current: () -> Boolean)

/**
 * One client's complete native order as it was just read. A move answers with the order
 * that must be read back, so a later move in the same batch starts from verified evidence.
 */
internal interface BatchQueue {
    val size: Int
    /** Why nothing in this order can move now, or null. */
    val blocked: String?
    /** What a move can also set off in this client, or null. */
    val caution: String? get() = null
    /** Where this order keeps its own receipts when they are not kept with each job. */
    val receiptScope: String? get() = null
    /** A fresh answer whether the client still has this torrent. */
    suspend fun holds(hash: String): Boolean = false
    fun position(row: UnifiedTransferObservation): Int?
    /** Why this one job cannot move, or null. */
    fun problem(row: UnifiedTransferObservation): String? = null
    /** Null when the job is already there. */
    fun moved(row: UnifiedTransferObservation, edge: BatchQueueEdge): BatchQueue?
    suspend fun move(row: UnifiedTransferObservation, edge: BatchQueueEdge, authority: BatchQueueAuthority): ClientOperationOutcome
}

private val UNIDENTIFIED: String get() = tr("combined_batch_queue.every_transfer_in_this_clients_queue_must",
    "Every transfer in this client's queue must have its metadata and a known folder before its order can change.")

private suspend fun journaledQueueMove(
    authority: BatchQueueAuthority, key: ProtocolOperationReceiptOwner.Key,
    kind: ProtocolOperationKind = ProtocolOperationKind.QUEUE_ORDER, move: suspend () -> ClientOperationOutcome
): ClientOperationOutcome {
    val receipts = authority.receipts
    val ticket = receipts.begin(key, RemoteCredentialLock.capture().toString(), kind)
        ?: return ClientOperationOutcome.Refused(key.hash, tr("common.an_earlier_request_needs_checking_first",
            "An earlier request needs checking first"))
    return try {
        var sent = false
        val outcome = try {
            withContext(receipts.writeContext(ticket, authority.current) { sent = true }) { move() }
        } catch (_: TimeoutCancellationException) { noReply(key.hash, sent) }
        receipts.complete(ticket, outcome)
        outcome
    } finally { receipts.cancel(ticket) }
}

/** This device, qBittorrent, Transmission and Deluge. */
internal class StoppedBatchQueue(
    private val client: ReviewedQueueClient, private val clientId: String, private val roster: ReviewedQueueRoster
) : BatchQueue {
    private val local = client is LocalTorrentClient
    override val size get() = roster.size
    override val blocked: String? get() = null
    override val caution get() = if (roster.allStopped) null else runningQueueNote(roster.notStopped)
    private fun hash(row: UnifiedTransferObservation) = row.qbittorrentRegistration?.takeIf { !local }?.locator ?: row.key.identity.legacyLocator()
    private fun fullOwner(row: UnifiedTransferObservation): LocalFolderOwner? {
        if (row.key.identity.v2 == null) return null
        if (!local) return row.qbittorrentRegistration?.takeIf { it.identity == row.key.identity && client is QBittorrentClient }?.queueOwner
        return LocalFolderOwner(row.key.identity, row.localRegistration ?: return null, row.reportedSaveFolder ?: return null)
    }
    override fun position(row: UnifiedTransferObservation) = roster.position(hash(row))
    override fun problem(row: UnifiedTransferObservation): String? = when {
        row.localIdentityUnresolved || row.key.identity.v2 != null && fullOwner(row) == null -> tr("combined_batch_queue.review_its_order_in_details",
            "Review its order in Details.")
        else -> roster.targetProblem(hash(row), fullOwner(row)?.token ?: row.localRegistration.orEmpty(), fullOwner(row))
    }
    override fun moved(row: UnifiedTransferObservation, edge: BatchQueueEdge) =
        roster.move(hash(row), edge.native, fullOwner(row))?.let { StoppedBatchQueue(client, clientId, it) }

    override suspend fun move(row: UnifiedTransferObservation, edge: BatchQueueEdge, authority: BatchQueueAuthority): ClientOperationOutcome {
        val hash = hash(row)
        if (!LocalMutationFence.awaitInventory(clientId)) return ClientOperationOutcome.Refused(hash, tr("combined_batch_queue.waiting_for_a_fresh_list_of_this",
            "Waiting for a fresh list of this device"))
        val full = fullOwner(row)
        val registration = row.qbittorrentRegistration
        if (full != null && client is QBittorrentClient && registration != null) return journaledQueueMove(authority,
            ProtocolOperationReceiptOwner.Key(clientId, registration.receiptHash), ProtocolOperationKind.QBITTORRENT_QUEUE_ORDER) {
            client.moveReportedInQueue(registration, roster, edge.native)
        }
        if (full != null) return (client as LocalTorrentClient).moveVerifiedQueue(full, roster, edge.native,
            authority.receipts, authority.current)
        return journaledQueueMove(authority, ProtocolOperationReceiptOwner.Key(clientId, hash)) {
            client.moveInStoppedQueue(hash, roster, edge.native)
        }
    }
    private val BatchQueueEdge.native get() = if (this == BatchQueueEdge.FRONT) QueueOrderMove.FRONT else QueueOrderMove.BACK
}

/** aria2's waiting list, which also holds downloads that are not torrents. */
internal class AriaBatchQueue(private val read: Aria2Rpc.RegistrationRead, private val review: Aria2Rpc.QueueReview) : BatchQueue {
    private val rows get() = review.roster.rows
    override val size get() = rows.size
    override val blocked get() = when {
        review.roster.mayChange || rows.size < 2 -> null
        else -> tr("combined_batch_queue.the_active_aria2_jobs_could_not_be",
            "The active aria2 jobs could not be confirmed. Refresh and try again.")
    }
    override val receiptScope get() = read.queueScope
    override suspend fun holds(hash: String) = read.freshInventory().torrents.any { it.infoHash == hash }
    private fun native(row: UnifiedTransferObservation) = rows.singleOrNull { it.torrent?.infoHash == row.key.infoHash }
    override fun position(row: UnifiedTransferObservation) = native(row)?.let { rows.indexOf(it) + 1 }
    override fun moved(row: UnifiedTransferObservation, edge: BatchQueueEdge): BatchQueue? {
        val job = native(row) ?: return null
        val target = review.roster.target(rows.indexOf(job) + 1, edge.aria) ?: return null
        return AriaBatchQueue(read, Aria2Rpc.QueueReview(review.binding, review.roster.moved(job, target), review.session))
    }
    override suspend fun move(row: UnifiedTransferObservation, edge: BatchQueueEdge, authority: BatchQueueAuthority) =
        journaledQueueMove(authority, ProtocolOperationReceiptOwner.Key(read.queueScope, row.key.infoHash)) {
            read.moveInWaitingQueue(review, requireNotNull(native(row)), edge.aria)
        }
    private val BatchQueueEdge.aria get() = if (this == BatchQueueEdge.FRONT) Aria2QueueMove.FRONT else Aria2QueueMove.BACK
}

/** BiglyBT, whose downloads and seeds can be ranked apart. The front is then the front of the job's own group. */
internal class BiglyBatchQueue(private val reports: BiglyBtRpc.Reports, private val review: BiglyBtRpc.QueueReview) : BatchQueue {
    private val rows get() = review.roster.rows
    override val size get() = rows.size
    override val blocked get() = if (review.roster.movable) null else UNIDENTIFIED
    override val receiptScope get() = reports.queueScope
    override suspend fun holds(hash: String) = rows.any { it.hash.equals(hash, ignoreCase = true) }
    private fun native(row: UnifiedTransferObservation) = rows.singleOrNull { it.hash.equals(row.key.infoHash, ignoreCase = true) }
    override fun position(row: UnifiedTransferObservation) = native(row)?.let { rows.indexOf(it) + 1 }
    override fun moved(row: UnifiedTransferObservation, edge: BatchQueueEdge) = native(row)?.let { job ->
        review.roster.move(job, edge.bigly)?.let {
            BiglyBatchQueue(reports, BiglyBtRpc.QueueReview(review.binding, review.instance, it))
        }
    }
    override suspend fun move(row: UnifiedTransferObservation, edge: BatchQueueEdge, authority: BatchQueueAuthority) =
        journaledQueueMove(authority, ProtocolOperationReceiptOwner.Key(reports.queueScope, row.key.infoHash)) {
            reports.moveInQueue(review, requireNotNull(native(row)), edge.bigly)
        }
    private val BatchQueueEdge.bigly get() = if (this == BatchQueueEdge.FRONT) BiglyBtQueueMove.FRONT else BiglyBtQueueMove.BACK
}

internal class BatchQueueTarget(val label: String, val read: suspend () -> BatchQueue?, val ownerCurrent: () -> Boolean)

/** One client's part of the reviewed change: where each selected job is now and where it will be. */
internal class BatchQueuePlan(
    val environment: EnvironmentId, val label: String, val queue: BatchQueue?, val edge: BatchQueueEdge,
    /** In the order the moves are sent. */
    val steps: List<UnifiedTransferObservation>, val lines: List<String>, val ownerCurrent: () -> Boolean
)

/**
 * Selected jobs keep their relative order. Moving to the front therefore starts with the
 * last selected job, and moving to the back with the first.
 */
internal fun planBatchQueue(
    environment: EnvironmentId, label: String, queue: BatchQueue?, rows: List<UnifiedTransferObservation>,
    edge: BatchQueueEdge, notes: List<String> = emptyList(), ownerCurrent: () -> Boolean
): BatchQueuePlan {
    fun none(reason: String) = BatchQueuePlan(environment, label, null, edge, emptyList(), notes + "$label: $reason", ownerCurrent)
    if (queue == null) return none(tr("combined_batch_queue.its_queue_order_could_not_be_read",
        "its queue order could not be read or cannot be changed here."))
    queue.blocked?.let { return none(it) }
    val problems = rows.associateWith { row ->
        if (queue.position(row) == null) tr("combined_batch_queue.it_has_no_place_in_this_queue", "It has no place in this queue.") else queue.problem(row)
    }
    val movable = rows.filter { problems[it] == null }.sortedBy { queue.position(it) }
    val order = if (edge == BatchQueueEdge.FRONT) movable.reversed() else movable
    val after = order.fold(queue) { now, row -> now.moved(row, edge) ?: now }
    val changes = movable.any { queue.position(it) != after.position(it) }
    val lines = notes + movable.map { row ->
        val from = queue.position(row)
        val to = after.position(row)
        "$label: ${row.displayName}, " + if (from == to) tr("combined_batch_queue.stays_at_of",
            "stays at {from} of {queueCount}.",
            from, queue.size) else tr("combined_batch_queue.from_to_of",
            "from {from} to {to} of {queueCount}.",
            from, to, queue.size)
    } + problems.mapNotNull { (row, reason) -> reason?.let { tr("combined_batch_queue.not_moved",
        "{label}: {displayName}, not moved. {value}",
        label, row.displayName, it) } }
    return BatchQueuePlan(environment, label, queue, edge, if (changes) order else emptyList(),
        lines + listOfNotNull(queue.caution?.takeIf { changes }?.let { "$label: $it" }), ownerCurrent)
}

/**
 * aria2 and BiglyBT keep an unconfirmed move with the queue, not with the job. This review has
 * just read that whole queue, so the move no longer needs its own check. It is never sent again.
 */
private suspend fun releaseCheckedMoves(queue: BatchQueue, receipts: ProtocolOperationReceiptOwner): Boolean {
    val pending = queue.receiptScope?.let(receipts::checkable).orEmpty()
    return pending.isNotEmpty() && pending.all { receipts.reconcile(it.ticket, queue.holds(it.ticket.key.hash)) }
}

/** Reads only. Nothing about a queue is changed before the resulting plan is confirmed. */
internal suspend fun reviewBatchQueues(
    rows: List<UnifiedTransferObservation>, targets: Map<EnvironmentId, BatchQueueTarget>,
    labels: Map<EnvironmentId, String>, edge: BatchQueueEdge, receipts: ProtocolOperationReceiptOwner
): List<BatchQueuePlan> = rows.groupBy { it.key.environment }.map { (environment, jobs) ->
    val target = targets[environment]
    if (target == null) BatchQueuePlan(environment, labels[environment] ?: environment.value, null, edge, emptyList(),
        listOf(tr("combined_batch_queue.this_clients_queue_order_cannot_be_changed",
            "{labels}: this client's queue order cannot be changed here.",
            labels[environment] ?: environment.value)), { false })
    else {
        var checked = false
        val queue = readOrNull {
            withContext(Dispatchers.IO) {
                target.read()?.also { if (target.ownerCurrent()) checked = releaseCheckedMoves(it, receipts) }
            }
        }?.takeIf { target.ownerCurrent() }
        planBatchQueue(environment, target.label, queue, jobs, edge,
            if (checked) listOf(tr("combined_batch_queue.an_earlier_unconfirmed_move_was_checked_this",
                "{targetLabel}: an earlier unconfirmed move was checked. This is the order now.",
                target.label)) else emptyList(),
            target.ownerCurrent)
    }
}

/** One confirmed change at a time. The first result that is not verified ends the batch; nothing is retried. */
internal suspend fun runBatchQueues(
    plans: List<BatchQueuePlan>, receipts: ProtocolOperationReceiptOwner, current: () -> Boolean
): List<String> {
    val results = mutableListOf<String>()
    for (plan in plans) {
        var queue = plan.queue ?: continue
        val authority = BatchQueueAuthority(receipts) { current() && plan.ownerCurrent() }
        var moved = 0
        for (row in plan.steps) {
            val next = queue.moved(row, plan.edge) ?: continue
            val outcome = if (!authority.current()) ClientOperationOutcome.Refused(row.key.infoHash, tr("common.the_connection_changed",
                "The connection changed"))
                else try { withContext(Dispatchers.IO) { queue.move(row, plan.edge, authority) } }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { ClientOperationOutcome.Uncertain(row.key.infoHash, tr("common.unexpected_failure",
                    "unexpected failure")) }
            if (outcome !is ClientOperationOutcome.Verified) {
                if (moved > 0) results += tr("combined_batch_queue.confirmed", "{planLabel}: {moved} confirmed.", plan.label, moved)
                results += tr("combined_batch_queue.the_batch_stopped_here",
                    "{displayName}: {protocolOperationTextDescrib} The batch stopped here.",
                    row.displayName, ProtocolOperationText.describe(tr("common.change_queue_order", "Change queue order"), outcome, plan.label))
                return results
            }
            queue = next
            moved++
        }
        if (moved > 0) results += tr("combined_batch_queue.moved_to_the_confirmed",
            "{planLabel}: moved to the {edgeLabel}, confirmed.",
            plan.label, plan.edge.label)
    }
    return results.ifEmpty { listOf(tr("combined_batch_queue.nothing_needed_to_move", "Nothing needed to move.")) }
}

/** The clients in this selection whose native queue order Chunks can review and change. */
internal fun batchQueueTargets(
    profiles: List<CombinedReadOnlyProtocolProfile>, allowed: Set<EnvironmentId>, labels: Map<EnvironmentId, String>,
    registration: (CombinedReadOnlyProtocolProfile) -> CombinedReadOnlyProtocolListing?,
    ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean, local: LocalTorrentClient?
): Map<EnvironmentId, BatchQueueTarget> = profiles.filter { it.environment in allowed }.mapNotNull { profile ->
    val listed = registration(profile)
    val typed = profile.operations
    val read: suspend () -> BatchQueue? = when {
        listed?.ariaRegistration != null -> { -> listed.ariaRegistration.let { AriaBatchQueue(it, it.reviewQueue()) } }
        listed?.biglyReports != null -> { -> listed.biglyReports.let { BiglyBatchQueue(it, it.reviewQueue()) } }
        typed != null -> { ->
            val operations = typed()
            val client = operations.client
            val version = operations.session().version
            val supported = client is TransmissionClient ||
                client is QBittorrentClient && version in QBittorrentClient.queueOrderVersions ||
                client is DelugeClient && version in delugeQueueOrderVersions
            if (supported) StoppedBatchQueue(client as ReviewedQueueClient, profile.id, client.queueRoster()) else null
        }
        else -> return@mapNotNull null
    }
    profile.environment to BatchQueueTarget(labels[profile.environment]?.withoutRemotePrefix() ?: profile.label, read) {
        ownerCurrent(profile)
    }
}.toMap() + if (local == null) emptyMap() else {
    val engine = LocalEngineHolder.current()
    mapOf(EnvironmentSnapshots.LOCAL to BatchQueueTarget(tr("common.this_device_2", "This device"), {
        StoppedBatchQueue(local, EnvironmentSnapshots.LOCAL.value, local.queueRoster())
    }) { engine != null && LocalEngineHolder.current() === engine })
}

/** Queue priority for the selected jobs: one read-only review, then one separate consent. */
@Composable
internal fun CombinedBatchQueuePriority(
    selected: List<UnifiedTransferObservation>, enabled: Boolean, targets: () -> Map<EnvironmentId, BatchQueueTarget>,
    labels: Map<EnvironmentId, String>, scope: CoroutineScope, current: () -> Boolean,
    onRunning: (Boolean) -> Unit, onDone: (List<String>, Set<EnvironmentId>) -> Unit
) {
    if (selected.isEmpty()) return
    val keys = selected.mapTo(mutableSetOf()) { it.key }
    var reading by remember(keys) { mutableStateOf(false) }
    var plans by remember(keys) { mutableStateOf<List<BatchQueuePlan>?>(null) }
    val reader = rememberCoroutineScope()
    val shown = plans
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (shown == null) {
            Text(tr("combined_batch_queue.queue_priority", "Queue priority"), style = MaterialTheme.typography.titleSmall)
            ResponsiveActionGroup { actionModifier ->
                BatchQueueEdge.entries.forEach { edge ->
                    OutlinedButton(onClick = {
                        reading = true
                        val rows = selected
                        reader.launch {
                            try { plans = reviewBatchQueues(rows, targets(), labels, edge, ProtocolOperationReceipts.owner).takeIf { current() } }
                            finally { reading = false }
                        }
                    }, enabled = enabled && !reading,
                        modifier = actionModifier.heightIn(min = 48.dp).testTag("chunks.batch_queue.${edge.label}")) {
                        Text(tr("combined_batch_queue.move_to", "Move to {edgeLabel}…", edge.label))
                    }
                }
            }
            if (reading) Text(tr("combined_batch_queue.reading_each_clients_queue", "Reading each client's queue…"),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        } else {
            BatchQueueReview(shown, enabled, onCancel = { plans = null }) {
                plans = null
                onRunning(true)
                scope.launch {
                    try {
                        // What was already sent is reported even when the review behind it has ended.
                        val lines = runBatchQueues(shown, ProtocolOperationReceipts.owner, current)
                        onDone(lines, shown.filter { it.steps.isNotEmpty() }.mapTo(mutableSetOf()) { it.environment })
                    } finally { onRunning(false) }
                }
            }
        }
    }
}

@Composable
private fun BatchQueueReview(plans: List<BatchQueuePlan>, enabled: Boolean, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val lines = plans.flatMap { it.lines }
    val moves = plans.any { it.steps.isNotEmpty() }
    val confirmBroadChange = rememberBroadChangeGate()
    Text(if (moves) tr("combined_batch_queue.move_these_jobs_to_the_of_their",
        "Move these jobs to the {edgeLabel} of their own client's queue, one at a time. They keep their order among themselves, and " +
        "other jobs keep theirs. The first unconfirmed result stops the batch.",
        plans.first().edge.label)
        else tr("combined_batch_queue.nothing_here_can_move_now", "Nothing here can move now."), style = MaterialTheme.typography.bodyMedium)
    lines.take(20).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (lines.size > 20) Text(tr("common.and_more_2", "and {linesCount} more", lines.size - 20), style = MaterialTheme.typography.bodySmall)
    ResponsiveActionGroup { actionModifier ->
        if (moves) Button(onClick = { confirmBroadChange(plans.sumOf { it.steps.size }, onConfirm) }, enabled = enabled,
            modifier = actionModifier.heightIn(min = 48.dp).testTag("chunks.batch_queue.confirm")) { Text(tr("combined_batch_queue.confirm_queue_change",
                "Confirm queue change")) }
        OutlinedButton(onClick = onCancel, modifier = actionModifier.heightIn(min = 48.dp)) { Text(if (moves) tr("common.cancel", "Cancel") else tr("common.close",
            "Close")) }
    }
}
