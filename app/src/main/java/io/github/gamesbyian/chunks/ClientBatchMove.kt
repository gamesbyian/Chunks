package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.FullIdentityJobTransfer
import io.github.gamesbyian.chunks.rpc.FullJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** One selected job as listed when the person reviewed the batch. */
internal data class ClientBatchJob(val key: UnifiedTransferKey, val name: String, val started: Boolean)

/**
 * One batch line. [stopped] ends the batch: nothing after an unconfirmed request is attempted.
 * [attention] lines stay listed even when the item is [done].
 */
internal data class ClientBatchResult(val name: String, val text: String, val done: Boolean, val stopped: Boolean = false,
                                      val attention: Boolean = !done)

/** Why this job cannot take part, before anything is read or written. */
internal fun clientBatchRefusal(job: ClientBatchJob, connections: Map<String, ProtocolMoveTarget>,
                                target: ProtocolMoveTarget, receipts: ProtocolOperationReceiptOwner,
                                holdsFullIdentity: (ProtocolMoveTarget) -> Boolean = { it.fullPort() != null }): String? {
    val full = job.key.identity.v2 != null
    val hash = if (full) job.key.storedIdentity() else job.key.infoHash
    val from = job.key.environment.value
    return when {
        from == target.id -> tr("client_batch_move.already_on", "Already on {targetLabel}", target.label)
        !full && !Regex("[0-9a-f]{40}").matches(hash) -> tr("client_batch_move.this_torrent_format_cannot_be_copied_yet",
            "This torrent format cannot be copied yet")
        connections[from] == null -> tr("client_batch_move.its_client_is_not_connected", "Its client is not connected")
        connections.getValue(from).addOnly -> tr("client_batch_move.copy_or_move_this_job_from_its",
            "Copy or move this job from its own Details")
        full && !(holdsFullIdentity(connections.getValue(from)) && holdsFullIdentity(target)) ->
            tr("client_batch_move.its_client_or_cannot_copy_this_torrent",
                "Its client or {targetLabel} cannot copy this torrent format",
                target.label)
        receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(from, hash)) ||
            receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(target.id, hash)) -> tr("common.an_earlier_request_needs_checking_first",
                "An earlier request needs checking first")
        else -> null
    }
}

/**
 * Copies each job to one exact destination, one at a time, through the same receipt, journal
 * and readback as a single Copy. A verified item is durable on its own, so an interrupted batch
 * keeps every finished item. The first result that cannot be confirmed stops the batch.
 */
internal suspend fun copyClientJobs(
    context: Context, receipts: ProtocolOperationReceiptOwner, jobs: List<ClientBatchJob>,
    connections: Map<String, ProtocolMoveTarget>, target: ProtocolMoveTarget, start: Boolean,
    current: () -> Boolean, read: (ProtocolMoveTarget) -> ClientOperations = { it.createOperations() },
    /** Also give each copy its original's own speed limits and seeding rule. */
    carryRules: Boolean = false,
    onResult: (ClientBatchResult) -> Unit
) {
    for ((index, job) in jobs.withIndex()) {
        val hash = job.key.infoHash
        val refusal = clientBatchRefusal(job, connections, target, receipts)
        val source = connections[job.key.environment.value]
        if (refusal != null || source == null) {
            onResult(ClientBatchResult(job.name, refusal ?: tr("client_batch_move.its_client_is_not_connected",
                "Its client is not connected"), done = false))
            continue
        }
        val owner = { current() && source.ownerCurrent() && target.ownerCurrent() }
        if (job.key.identity.v2 != null) {
            val line = copyFullJob(context, receipts, source, target, job, jobs.size - index, owner, read, carryRules)
            onResult(line)
            if (line.stopped) return
            continue
        }
        val targetKey = ProtocolOperationReceiptOwner.Key(target.id, hash)
        val ticket = if (!LocalMutationFence.awaitInventory(target.id) || !owner()) null else receipts.begin(targetKey,
            RemoteCredentialLock.capture().toString(), ProtocolOperationKind.COPY_TARGET)
        if (ticket == null) {
            onResult(notAttempted(job.name, jobs.size - index))
            return
        }
        val line = try {
            val operations = try { read(source) } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            if (operations == null) ClientBatchResult(job.name, tr("client_batch_move.not_changed_could_not_open_its_client",
                "Not changed. Could not open its client"), done = false)
            else copyOne(context, receipts, ticket, operations, source, target, job, start && job.started && startsCopies(target), owner, carryRules)
        } catch (cancel: CancellationException) {
            // The write fence cancels when the connection changes. The batch itself is still running.
            currentCoroutineContext().ensureActive()
            receipts.cancel(ticket)
            interrupted(job.name, jobs.size - index, receipts.blocksWrite(targetKey))
        } finally { receipts.cancel(ticket) }
        onResult(line)
        if (line.stopped) return
    }
}

/** One v2 or hybrid job, always added stopped, through the same receipt, journal and readback as a single Copy. */
private suspend fun copyFullJob(
    context: Context, receipts: ProtocolOperationReceiptOwner, source: ProtocolMoveTarget, target: ProtocolMoveTarget,
    job: ClientBatchJob, remaining: Int, owner: () -> Boolean, read: (ProtocolMoveTarget) -> ClientOperations, carryRules: Boolean
): ClientBatchResult {
    val stored = job.key.storedIdentity()
    val targetKey = ProtocolOperationReceiptOwner.Key(target.id, stored)
    val ticket = if (!LocalMutationFence.awaitInventory(target.id) || !owner()) null else receipts.begin(targetKey,
        RemoteCredentialLock.capture().toString(), ProtocolOperationKind.FULL_COPY_TARGET)
    if (ticket == null) return notAttempted(job.name, remaining)
    return try {
        val from = try { read(source).client as? FullIdentityJobPort }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        val to = try { target.fullPort() }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        if (from == null || to == null) return ClientBatchResult(job.name, tr("client_batch_move.not_changed_could_not_open_both_clients",
            "Not changed. Could not open both clients"),
            done = false)
        val media = io.github.gamesbyian.chunks.media.ChunksMedia.get(context).controller
        // A repeated batch must not replace an earlier verified history entry with a refusal.
        val absent = try { to.fullJob(job.key.identity) == null }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { false }
        val attempt = performFullJobCopy(TransferMoveStore(context), receipts, ticket, FullIdentityJobTransfer(from, to),
            job.key.identity, source.id, target.id,
            { media.prepareJobCopy(job.key.identity, source.id, target.id) },
            fullJobHistory(context, source.aliasScope, target.aliasScope, stored).takeIf { absent }, ownerCurrent = owner)
        when (val result = attempt.result) {
            is FullIdentityJobTransfer.CopyResult.Refused ->
                ClientBatchResult(job.name, tr("common.not_changed", "Not changed. {reason}", result.reason), done = false)
            is FullIdentityJobTransfer.CopyResult.NotCopied -> describe(job.name, result.outcome, "")
            is FullIdentityJobTransfer.CopyResult.Copied -> {
                val namesKept = carryFullJobNames(context, stored, source.id, source.aliasScope, target, owner)
                val notes = listOfNotNull(
                    tr("client_batch_move.the_move_could_not_be_saved_remove",
                        "The move could not be saved. Remove the original job in Details if you want to finish it")
                        .takeIf { attempt.record == null },
                    tr("client_batch_move.its_names_in_chunks_may_not_have", "Its names in Chunks may not have been kept").takeIf { !namesKept }) +
                    carried(context, carryRules, read(source), source, target, job, owner)
                ClientBatchResult(job.name, (listOf(tr("client_batch_move.copied_to", "Copied to {targetLabel}", target.label)) + notes).joinToString(". "),
                    done = true, attention = notes.isNotEmpty())
            }
        }
    } catch (cancel: CancellationException) {
        currentCoroutineContext().ensureActive()
        receipts.cancel(ticket)
        interrupted(job.name, remaining, receipts.blocksWrite(targetKey))
    } finally { receipts.cancel(ticket) }
}

/** This device reports a held or metadata-less Start as stopped, so its copies are always added stopped. */
private fun startsCopies(target: ProtocolMoveTarget) = target.id != EnvironmentSnapshots.LOCAL.value && !target.addOnly

private suspend fun copyOne(
    context: Context, receipts: ProtocolOperationReceiptOwner, ticket: ProtocolOperationReceiptOwner.Ticket,
    operations: ClientOperations, source: ProtocolMoveTarget, target: ProtocolMoveTarget, job: ClientBatchJob,
    start: Boolean, owner: () -> Boolean, carryRules: Boolean
): ClientBatchResult {
    val hash = job.key.infoHash
    // Settled before the copy record is touched: a repeated batch must not replace an earlier verified one.
    val present = try { target.createOperations().client.torrent(hash) != null }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return ClientBatchResult(job.name, tr("client_batch_move.not_changed_could_not_read_first",
            "Not changed. Could not read {targetLabel} first",
            target.label), done = false) }
    if (present) return ClientBatchResult(job.name, tr("client_batch_move.not_changed_already_on",
        "Not changed. Already on {targetLabel}",
        target.label), done = false)
    val history = if (source.aliasScope == null || target.aliasScope == null) null
        else RoutingHistory(context.noBackupFilesDir, source.aliasScope, target.aliasScope, hash)
    val begun = withContext(Dispatchers.IO) { if (owner()) history?.begin(RoutingHistory.Match.MANUAL) else null }
    val attempt = performJobCopy(context, receipts, ticket, operations, source.id, target, hash, start, ownerCurrent = owner)
    val copied = attempt.result as? ClientJobTransfer.CopyResult.Copied
    // Names, artwork and history are presentation only and never change the Copy's result.
    var namesKept = true
    try {
        val carried = if (copied == null) null
            else carryJobPresentation(context, hash, source.id, source.aliasScope, target, owner)
        namesKept = carried?.first != TransferAliasStore.MoveAliasCarry.FAILED
        if (history != null) {
            val recorded = settleJobCopyHistory(history, begun, attempt, carried?.first, carried?.second,
                keepNames = operations.client is LocalTorrentClient, originReviewed = { true }, ownerCurrent = owner)
            if (!recorded && operations.client is LocalTorrentClient) namesKept = false
        }
    } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { namesKept = false }
    val line = describe(job.name, attempt.outcome, tr("client_batch_move.copied_to_and_waiting_in_its_queue",
        "Copied to {targetLabel}{queued, select, yes { and waiting in its queue} other {}}",
        target.label, copied?.queued == true))
    if (copied == null) return line
    val notes = listOfNotNull(copied.note,
        tr("client_batch_move.the_move_could_not_be_saved_remove",
            "The move could not be saved. Remove the original job in Details if you want to finish it").takeIf { attempt.record == null },
        tr("client_batch_move.its_names_in_chunks_may_not_have", "Its names in Chunks may not have been kept").takeIf { !namesKept }) +
        carried(context, carryRules, operations, source, target, job, owner)
    return if (notes.isEmpty()) line else line.copy(text = (listOf(line.text) + notes).joinToString(". "), attention = true)
}

private suspend fun carried(context: Context, wanted: Boolean, operations: ClientOperations, source: ProtocolMoveTarget,
                            target: ProtocolMoveTarget, job: ClientBatchJob, owner: () -> Boolean): List<String> =
    if (!wanted) emptyList()
    else CarryJobRules.carry(context, operations.client, source.id, source.label, target, job.key.identity, owner).map { it.text }

/** A journaled Move with its original job as just read for this consent. */
internal class ReviewedClientMove private constructor(
    val record: TransferMove.Record, val source: ProtocolMoveTarget, val target: ProtocolMoveTarget,
    val name: String, val directory: String?, val job: ClientTorrent?, val full: FullJob?
) {
    constructor(record: TransferMove.Record, source: ProtocolMoveTarget, target: ProtocolMoveTarget, job: ClientTorrent) :
        this(record, source, target, job.name, job.downloadDirectory, job, null)
    constructor(record: TransferMove.Record, source: ProtocolMoveTarget, target: ProtocolMoveTarget, full: FullJob) :
        this(record, source, target, full.name, full.directory, null, full)

    /** It may be a different job that was added again, so it is never chosen without being asked for. */
    val changed = !TransferMove.sourceIdentityMatches(record, name, null, directory)
}

/** Moves whose source and destination are both connected now, of every listed client. */
internal fun finishableClientMoves(store: TransferMoveStore, connections: Map<String, ProtocolMoveTarget>):
    List<Triple<TransferMove.Record, ProtocolMoveTarget, ProtocolMoveTarget>> {
    val byScope = connections.values.associateBy { TransferMoveStore.scopeDigest(it.id) }
    return store.all(TransferMove.Direction.CLIENT_TO_CLIENT).mapNotNull { record ->
        val source = byScope[record.serverScopeDigest]
        val target = byScope[record.targetScopeDigest]
        if (record.stage != TransferMove.Stage.TARGET_VERIFIED || source == null || source.addOnly || target == null) null
        else Triple(record, source, target)
    }
}

/** Reads every original job for one combined consent. A job that cannot be read is left out. */
internal suspend fun reviewClientMoves(
    moves: List<Triple<TransferMove.Record, ProtocolMoveTarget, ProtocolMoveTarget>>,
    read: (ProtocolMoveTarget) -> ClientOperations = { it.createOperations() }
): List<ReviewedClientMove> = moves.mapNotNull { (record, source, target) ->
    try {
        val identity = record.fullIdentity
        if (identity == null) reviewRecordedSource(record, read(source))?.let { ReviewedClientMove(record, source, target, it) }
        else (read(source).client as? FullIdentityJobPort)?.fullJob(identity)
            ?.let { ReviewedClientMove(record, source, target, it) }
    } catch (cancel: CancellationException) { throw cancel }
      catch (_: Exception) { null }
}

/** Removes only the reviewed original jobs, one at a time, stopping at the first unconfirmed result. */
internal suspend fun finishClientMoves(
    context: Context, receipts: ProtocolOperationReceiptOwner, moves: List<ReviewedClientMove>,
    current: () -> Boolean, read: (ProtocolMoveTarget) -> ClientOperations = { it.createOperations() },
    onResult: (ClientBatchResult) -> Unit
) {
    val store = TransferMoveStore(context)
    // One original can have been copied to two clients. It is removed once, for a copy that still exists.
    val unique = moves.groupBy { it.source.id to it.record.infoHash }.values.toList()
    for ((index, copies) in unique.withIndex()) {
        val move = copies.singleOrNull() ?: copies.firstOrNull { copy ->
            val held = try {
                val identity = copy.record.fullIdentity
                val client = read(copy.target).client
                if (identity == null) client.torrent(copy.record.infoHash) != null
                else (client as? FullIdentityJobPort)?.fullJob(identity) != null
            }
                catch (cancel: CancellationException) { currentCoroutineContext().ensureActive(); false }
                catch (_: Exception) { false }
            held && !receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(copy.target.id, copy.record.infoHash))
        } ?: copies.first()
        val hash = move.record.infoHash
        val sourceKey = ProtocolOperationReceiptOwner.Key(move.source.id, hash)
        val targetKey = ProtocolOperationReceiptOwner.Key(move.target.id, hash)
        if (receipts.blocksWrite(sourceKey) || receipts.blocksWrite(targetKey)) {
            onResult(ClientBatchResult(move.name, tr("client_batch_move.not_changed_an_earlier_request_needs_checking",
                "Not changed. An earlier request needs checking first"), done = false))
            continue
        }
        val owner = { current() && move.source.ownerCurrent() && move.target.ownerCurrent() }
        val job = move.job
        if (job == null) {
            val line = finishFullMove(store, receipts, move, unique.size - index, owner, read)
            onResult(line)
            if (line.stopped) return
            continue
        }
        val ticket = if (!LocalMutationFence.awaitInventory(move.source.id) || !owner()) null
            else receipts.begin(sourceKey, RemoteCredentialLock.capture().toString(), ProtocolOperationKind.RETIRE_SOURCE)
        if (ticket == null) {
            onResult(notAttempted(move.name, unique.size - index))
            return
        }
        val line = try {
            val outcome = finishJobMove(store, receipts, ticket, move.record, job, move.source.id, move.target.id,
                { read(move.source) to read(move.target) }, owner)
            describe(move.name, outcome, tr("client_batch_move.moved_original_job_removed_from_files_kept",
                "Moved. Original job removed from {sourceLabel}; files kept",
                move.source.label))
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            receipts.cancel(ticket)
            interrupted(move.name, unique.size - index, receipts.blocksWrite(sourceKey))
        } catch (_: Exception) {
            val outcome = ClientOperationOutcome.Uncertain(hash, tr("common.unexpected_failure", "unexpected failure"))
            receipts.complete(ticket, outcome)
            describe(move.name, outcome, "")
        } finally { receipts.cancel(ticket) }
        onResult(line)
        if (line.stopped) return
    }
}

private suspend fun finishFullMove(
    store: TransferMoveStore, receipts: ProtocolOperationReceiptOwner, move: ReviewedClientMove, remaining: Int,
    owner: () -> Boolean, read: (ProtocolMoveTarget) -> ClientOperations
): ClientBatchResult {
    val sourceKey = ProtocolOperationReceiptOwner.Key(move.source.id, move.record.infoHash)
    val reviewed = move.full
    if (reviewed == null || !LocalMutationFence.awaitInventory(move.source.id) || !owner()) return notAttempted(move.name, remaining)
    return try {
        val ports = try {
            (read(move.source).client as? FullIdentityJobPort) to (read(move.target).client as? FullIdentityJobPort)
        } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        val from = ports?.first
        val to = ports?.second
        if (from == null || to == null)
            return ClientBatchResult(move.name, tr("client_batch_move.not_changed_could_not_open_both_clients_2",
                "Not changed. Could not open both clients; source kept"), done = false)
        val outcome = finishFullJobMove(store, receipts, move.record, reviewed, FullIdentityJobTransfer(from, to),
            move.source.id, move.target.id) {
            owner() && !receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(move.target.id, move.record.infoHash))
        }
        describe(move.name, outcome, tr("client_batch_move.moved_original_job_removed_from_files_kept",
            "Moved. Original job removed from {sourceLabel}; files kept",
            move.source.label))
    } catch (cancel: CancellationException) {
        currentCoroutineContext().ensureActive()
        interrupted(move.name, remaining, receipts.blocksWrite(sourceKey))
    } catch (_: Exception) {
        ClientBatchResult(move.name, tr("client_batch_move.not_confirmed_check_this_transfer_in_details",
            "Not confirmed. Check this transfer in Details"), done = false, stopped = true)
    }
}

/** The connection changed during this item. [sent]: its request may already have gone out. */
private fun interrupted(name: String, remaining: Int, sent: Boolean) = if (!sent) notAttempted(name, remaining)
    else ClientBatchResult(name, tr("client_batch_move.not_confirmed_the_connection_changed_nothing_is",
        "Not confirmed. The connection changed{detail}. Nothing is repeated. Check this transfer in Details",
        (if (remaining > 1) tr("client_batch_move.and_more_were_not_attempted", ", and {remaining} more were not attempted", remaining - 1) else "")), done = false, stopped = true)

private fun notAttempted(name: String, remaining: Int) = ClientBatchResult(name,
    if (remaining == 1) tr("client_batch_move.not_attempted_the_connection_changed_or_an",
        "Not attempted. The connection changed or an earlier request needs checking")
    else tr("client_batch_move.not_attempted_with_more_the_connection_changed",
        "Not attempted, with {remaining} more. The connection changed or an earlier request needs checking",
        remaining - 1),
    done = false, stopped = true)

private fun describe(name: String, outcome: ClientOperationOutcome, done: String): ClientBatchResult = when (outcome) {
    is ClientOperationOutcome.Verified -> ClientBatchResult(name, done, done = true)
    is ClientOperationOutcome.Refused -> ClientBatchResult(name, tr("common.not_changed", "Not changed. {reason}", outcome.reason), done = false)
    is ClientOperationOutcome.Pending, is ClientOperationOutcome.Uncertain -> ClientBatchResult(name,
        tr("client_batch_move.not_confirmed_the_batch_stopped_here_and",
            "Not confirmed. The batch stopped here and nothing is repeated. Check this transfer in Details"), done = false, stopped = true)
}

/** Outlives the list item and a reconnection, so what a batch did is never lost with either. */
internal class ClientBatchMoveState {
    var working by mutableStateOf(false)
    var results by mutableStateOf<List<ClientBatchResult>>(emptyList())
    var requested by mutableStateOf(0)
    /** Results name jobs, so they are shown only while every client involved is connected and visible. */
    var clients by mutableStateOf<Set<String>>(emptySet())
}

/**
 * Copy or move the selected jobs to one other client, then finish moves in one separately
 * reviewed step. The finish step also offers moves left over from earlier screens.
 */
@Composable
internal fun ClientBatchMovePanel(
    state: ClientBatchMoveState, jobs: List<ClientBatchJob>, connections: List<ProtocolMoveTarget>, enabled: Boolean,
    /** Batch identity, privacy and credentials are all still those this panel was drawn for. */
    current: () -> Boolean, scope: CoroutineScope, onRunning: (Boolean) -> Unit, onChanged: (Set<String>) -> Unit,
    /** Opens a client for an existing job. Unlike a destination, this never starts the local engine. */
    read: (ProtocolMoveTarget) -> ClientOperations = { it.createOperations() },
    receipts: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner
) {
    val context = LocalContext.current.applicationContext
    val byId = connections.associateBy { it.id }
    val results = state.results
    val ready = enabled && !state.working && !receipts.restoreBlocked
    fun work(requested: Int, touched: Set<String>, block: suspend (() -> Boolean) -> Unit) {
        if (state.working || !current()) return
        state.working = true
        state.results = emptyList()
        state.requested = requested
        state.clients = touched
        // Captured with this consent: a later sign-in or lock ends the batch, an earlier one does not.
        val credentials = RemoteCredentialLock.capture()
        onRunning(true)
        scope.launch {
            try { block { current() && RemoteCredentialLock.current(credentials) } } finally {
                state.working = false
                onRunning(false)
                if (current()) onChanged(touched)
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (jobs.isNotEmpty() && connections.any { target -> jobs.any { it.key.environment.value != target.id } })
            ClientBatchCopy(jobs, connections, byId, ready, receipts) { target, start ->
                val chosen = jobs
                work(chosen.size, chosen.mapTo(mutableSetOf(target.id)) { it.key.environment.value }) { owner ->
                    copyClientJobs(context, receipts, chosen, byId, target, start, owner, read, CarryJobRules.chosen(context)) { state.results += it }
                }
            }
        if (state.working) Text(tr("client_batch_move.working_one_job_at_a_time_finished",
            "Working, one job at a time. {resultsCount} finished.",
            results.size), style = MaterialTheme.typography.bodySmall)
        if (results.isNotEmpty() && !byId.keys.containsAll(state.clients))
            Text(tr("client_batch_move.results_of_the_last_batch_appear_here",
                "Results of the last batch appear here when all of its clients are connected and unlocked."),
                style = MaterialTheme.typography.bodySmall)
        else if (results.isNotEmpty()) Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(tr("client_batch_move.of_done", "{resultsCount} of {requested} done", results.count { it.done }, state.requested), style = MaterialTheme.typography.titleSmall)
            // Everything that needs attention is listed; long runs of successes are summarized above.
            results.filter { it.attention }.forEach {
                Text("${it.name.take(80)}: ${it.text}.", style = MaterialTheme.typography.bodySmall)
            }
        }
        FinishClientMoves(byId, ready, read) { moves ->
            work(moves.distinctBy { it.source.id to it.record.infoHash }.size,
                moves.flatMapTo(mutableSetOf()) { listOf(it.source.id, it.target.id) }) { owner ->
                finishClientMoves(context, receipts, moves, owner, read) { state.results += it }
            }
        }
    }
}

@Composable
private fun ClientBatchCopy(
    jobs: List<ClientBatchJob>, connections: List<ProtocolMoveTarget>, byId: Map<String, ProtocolMoveTarget>,
    ready: Boolean, receipts: ProtocolOperationReceiptOwner, onCopy: (ProtocolMoveTarget, Boolean) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    var targetId by remember(jobs) { mutableStateOf<String?>(null) }
    var start by remember(jobs) { mutableStateOf(false) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = { open = !open }, enabled = ready,
        modifier = button.testTag(ChunksSemantics.CLIENT_BATCH_MOVE)) {
        Text(if (open) tr("common.hide_copy_or_move", "Hide copy or move") else tr("client_batch_move.copy_or_move_selected_to_another_client",
            "Copy or move {jobsCount} selected to another client…",
            jobs.size))
    }
    if (!open) return
    for (candidate in connections) FilterChip(selected = targetId == candidate.id, enabled = ready,
        onClick = { targetId = candidate.id }, label = { Text(candidate.label) },
        modifier = Modifier.heightIn(min = 48.dp).testTag(ChunksSemantics.CLIENT_BATCH_MOVE + "." + candidate.id))
    val target = targetId?.let(byId::get) ?: return
    val full = remember(connections.map { it.id to it.connectionWitness }) {
        connections.filter { it.fullPort() != null }.mapTo(mutableSetOf()) { it.id }
    }
    val refused = jobs.mapNotNull { job ->
        clientBatchRefusal(job, byId, target, receipts) { it.id in full }?.let { job to it }
    }
    val count = jobs.size - refused.size
    Text(tr("client_batch_move.adds_job_to_in_its_default_folder",
        "Adds {count} {count, plural, one {job} other {jobs}} to {targetLabel} in its default folder, one at a time. Downloaded files " +
        "are not transferred, and the original jobs are kept until you finish the move separately. The batch stops at the first " +
        "result it cannot confirm.",
        count, target.label), style = MaterialTheme.typography.bodySmall)
    refused.groupBy({ it.second }, { it.first.name }).forEach { (reason, names) ->
        Text("$reason: ${names.take(5).joinToString { it.take(60) }}" + (if (names.size > 5) tr("common.and_more",
            " and {namesCount} more",
            names.size - 5) else ""),
            style = MaterialTheme.typography.bodySmall)
    }
    if (jobs.any { it.key.identity.v2 != null })
        Text(tr("client_batch_move.v2_and_hybrid_copies_are_always_added", "v2 and hybrid copies are always added stopped."), style = MaterialTheme.typography.bodySmall)
    if (!startsCopies(target)) Text(target.copyNote ?: tr("client_batch_move.copies_on_this_device_are_added_stopped",
        "Copies on this device are added stopped."), style = MaterialTheme.typography.bodySmall)
    else FilterChip(selected = start, enabled = ready, onClick = { start = !start }, modifier = Modifier.heightIn(min = 48.dp),
        label = { Text(if (start) tr("client_batch_move.start_copies_of_jobs_that_are_started", "Start copies of jobs that are started now") else tr("client_batch_move.add_every_copy_stopped",
            "Add every copy stopped")) })
    CarryRulesChoice(ready)
    Button(onClick = { open = false; onCopy(target, start) }, enabled = ready && count > 0,
        modifier = button.testTag(ChunksSemantics.CLIENT_BATCH_MOVE_CONFIRM)) {
        Text(tr("client_batch_move.copy_to", "Copy {count} to {targetLabel}", count, target.label))
    }
}

@Composable
private fun FinishClientMoves(byId: Map<String, ProtocolMoveTarget>, ready: Boolean,
                              read: (ProtocolMoveTarget) -> ClientOperations, onFinish: (List<ReviewedClientMove>) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val revision by TransferMoveStore.clientRevision.collectAsState()
    val connected = byId.mapValues { it.value.connectionWitness }
    val moves by produceState(emptyList<Triple<TransferMove.Record, ProtocolMoveTarget, ProtocolMoveTarget>>(), context, revision, connected) {
        value = withContext(Dispatchers.IO) { finishableClientMoves(TransferMoveStore(context), byId) }
    }
    // Consent belongs to these exact records, connections and just-read jobs.
    var reviewed by remember(moves) { mutableStateOf<List<ReviewedClientMove>?>(null) }
    var reading by remember { mutableStateOf(false) }
    if (moves.isEmpty()) return
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val originals = moves.distinctBy { it.second.id to it.first.infoHash }.size
    Text(if (originals == 1) tr("client_batch_move.1_copied_job_still_has_its_original", "1 copied job still has its original.") else tr("client_batch_move.copied_jobs_still_have_their_originals",
        "{originals} copied jobs still have their originals.",
        originals),
        style = MaterialTheme.typography.titleSmall)
    val shown = reviewed
    if (shown == null) OutlinedButton(onClick = {
        reading = true
        val chosen = moves
        scope.launch {
            try {
                val found = reviewClientMoves(chosen, read)
                if (chosen == moves) reviewed = found
            } finally { reading = false }
        }
    }, enabled = ready && !reading, modifier = button.testTag(ChunksSemantics.CLIENT_BATCH_FINISH)) {
        Text(if (reading) tr("client_batch_move.reading_the_original_jobs", "Reading the original jobs…") else tr("client_batch_move.review_finishing_these_moves",
            "Review finishing these moves…"))
    } else {
        if (shown.size < moves.size) Text(tr("client_batch_move.could_not_be_read_and_will_be",
            "{movesCount} could not be read and will be left alone.",
            moves.size - shown.size),
            style = MaterialTheme.typography.bodySmall)
        ReviewedClientMoves(shown, ready) { reviewed = null; onFinish(it) }
        OutlinedButton(onClick = { reviewed = null }, modifier = button) { Text(tr("common.not_now", "Not now")) }
    }
}

@Composable
private fun ReviewedClientMoves(shown: List<ReviewedClientMove>, ready: Boolean, onFinish: (List<ReviewedClientMove>) -> Unit) {
    var chosen by remember(shown) { mutableStateOf(shown.filterNot { it.changed }.toSet()) }
    shown.forEachIndexed { index, move ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.CLIENT_BATCH_FINISH + "." + index)
            .toggleable(move in chosen, enabled = ready, role = Role.Checkbox) { on ->
                chosen = if (on) chosen + move else chosen - move
            }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("ClientBatchMove.1", move in chosen, onCheckedChange = null, enabled = ready)
            Column(Modifier.padding(start = 8.dp)) {
                Text(move.name.take(120), style = MaterialTheme.typography.bodyMedium)
                Text(tr("client_batch_move.remove_from_keep_on",
                    "Remove from {sourceLabel}, keep on {targetLabel}{directory}",
                    move.source.label, move.target.label, move.directory?.let { tr("client_batch_move.files_stay_in", ". Files stay in {value}", it.take(300)) }.orEmpty()),
                    style = MaterialTheme.typography.bodySmall)
                if (move.changed) Text(tr("client_batch_move.its_name_or_folder_changed_since_it",
                    "Its name or folder changed since it was copied. Check that it is the same job."),
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow)
            }
        }
    }
    if (shown.isEmpty()) return
    Text(tr("client_batch_move.removes_only_the_ticked_original_jobs_their",
        "Removes only the ticked original jobs. Their downloaded files stay where they are and keep using storage. Both clients are " +
        "checked again before each removal. To stop offering a move, open its original job and choose Keep both jobs."),
        style = MaterialTheme.typography.bodySmall)
    val confirmSensitive = rememberSensitiveActionGate()
    Button(onClick = {
        val run = { onFinish(shown.filter { it in chosen }) }
        if (chosen.size > 1) confirmSensitive(tr("client_batch_move.remove_original_transfers",
            "Remove {chosenCount} original transfers",
            chosen.size), run) else run()
    }, enabled = ready && chosen.isNotEmpty(), colors = RemovalColours.button(files = false),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.CLIENT_BATCH_FINISH_CONFIRM)) {
        val originals = chosen.distinctBy { it.source.id to it.record.infoHash }.size
        Text(if (originals == 1) tr("client_batch_move.remove_1_original_job_keep_files", "Remove 1 original job (keep files)") else tr("client_batch_move.remove_original_jobs_keep_files",
            "Remove {originals} original jobs (keep files)",
            originals))
    }
}
