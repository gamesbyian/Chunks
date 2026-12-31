package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.savedNoteText
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.model.sortedByNaturalPath
import io.github.gamesbyian.chunks.rpc.receiptHash
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.FinishInOrderRunner
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.rpc.RemoteFinishInOrderPort
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** One runner step for a server transfer, serialized with every other policy edit. */
internal suspend fun stepRemoteFinishInOrder(
    remote: RTorrentRemote, store: FinishInOrderStore, hash: String, ownerCurrent: () -> Boolean = { true }
): FinishInOrderRunner.Step? = FinishInOrderController.exclusive {
    if (!ownerCurrent()) return@exclusive null
    store.get(hash)?.let { record ->
        FinishInOrderRunner(RemoteFinishInOrderPort(remote) { h, r -> ownerCurrent() && store.update(h, r) })
            .step(hash, record)
    }
}

/** One runner step for a shared-port client transfer, serialized with every other policy edit. */
internal suspend fun stepClientFinishInOrder(
    operations: io.github.gamesbyian.chunks.rpc.ClientOperations,
    storedLevels: Set<io.github.gamesbyian.chunks.rpc.ClientFilePriority>,
    store: FinishInOrderStore, hash: String, ownerCurrent: () -> Boolean = { true },
    environment: String? = null
): FinishInOrderRunner.Step? = FinishInOrderController.exclusive {
    if (!ownerCurrent()) return@exclusive null
    store.get(hash)?.let { record ->
        FinishInOrderRunner(io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort(operations, storedLevels, environment) { h, r ->
            ownerCurrent() && store.update(h, r)
        }).step(hash, record)
    }
}

/** The same runner step for one v2 or hybrid qBittorrent job, bound to the complete registration. */
internal suspend fun stepReportedFinishInOrder(
    client: io.github.gamesbyian.chunks.rpc.QBittorrentClient,
    registration: io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity,
    store: FinishInOrderStore, ownerCurrent: () -> Boolean, environment: String
): FinishInOrderRunner.Step? = FinishInOrderController.exclusive {
    val hash = registration.receiptHash
    if (!ownerCurrent()) return@exclusive null
    store.get(hash)?.let { record ->
        val port = io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort(
            { client.reportedOrderFiles(registration) },
            { _, wanted, layoutValid, precondition ->
                kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence(ownerCurrent) +
                    io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary {
                        if (!ownerCurrent()) throw io.github.gamesbyian.chunks.rpc.ClientRefusedException(tr("common.the_connection_changed",
                            "The connection changed"))
                    }) {
                    client.setReportedFileLevels(registration, wanted) { layoutValid(it) && precondition(it) }
                }
            },
            setOf(io.github.gamesbyian.chunks.rpc.ClientFilePriority.NORMAL,
                io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH),
            environment) { h, r -> ownerCurrent() && store.update(h, r) }
        FinishInOrderRunner(port).step(hash, record)
    }
}

/** Finish in Order storage scopes: one per exact authenticated client identity. */
internal object FinishInOrderScopes {
    fun protocol(clientId: String): String {
        require(clientId.isNotBlank())
        return "protocol:$clientId"
    }
}

/** Server files in the planner's terms: index = rTorrent file index, priority mapped to bands. */
internal fun remoteFilesAsLocal(files: List<RemoteFile>): List<LocalTransferFile> =
    files.mapIndexed { index, file ->
        LocalTransferFile(index, file.path, file.sizeBytes, 0L, file.priority != 0,
            RemoteFinishInOrderPort.toPlanner(file.priority))
    }

/**
 * Server Add review option: after a verified stopped Add (and before any
 * Start), create a policy from the arranged or detected order and apply its
 * first verified step. Best effort with a plain result; it never retries the
 * Add or Start, and nothing is set up when no order is detected.
 */
internal suspend fun enableRemoteFinishInOrderAfterAdd(
    context: android.content.Context, remote: RTorrentRemote, scope: String, hash: String, arranged: AddFinishOrder? = null
): String {
    val store = FinishInOrderStore(context, scope)
    return enableServerFinishInOrderAfterAdd(store, hash, arranged,
        readFiles = { remoteFilesAsLocal(withContext(Dispatchers.IO) { remote.listFiles(hash) }) },
        step = { stepRemoteFinishInOrder(remote, store, hash) })
}

/** One job a waiting magnet request belongs to now, under the identity its policy is kept with. */
internal class OrderRequestJob(val owner: String, /** Null or empty until the file list has arrived. */
                               val files: suspend () -> List<LocalTransferFile>?)

/**
 * Turns saved magnet choices into ordinary policies once the client reports files. [jobFor] answers null only
 * when the client no longer lists the job, which drops its request. Saves a policy only: the caller's
 * ordinary step writes priorities. A file list without a recognisable order is remembered for the job.
 */
internal suspend fun planClientOrderRequests(
    store: FinishInOrderStore, ownerCurrent: () -> Boolean, jobFor: suspend (String) -> OrderRequestJob?
) {
    for (request in store.clientOrderRequests()) {
        if (!ownerCurrent()) return
        val (job, files) = try {
            val job = jobFor(request)
            job to if (job != null && store.openForNewAdd(job.owner)) job.files() else null
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            continue
        }
        if (!ownerCurrent()) return
        if (job == null || !store.openForNewAdd(job.owner)) {
            store.clearClientOrder(request)
            continue
        }
        if (files.isNullOrEmpty()) continue
        val policy = AddFinishOrder.plan(files, null).policy
        if (policy == null) {
            if (files.size > 1 && !store.setUnordered(job.owner, true)) continue
        } else if (!FinishInOrderController.exclusive {
                withContext(Dispatchers.IO) { store.saveForNewAdd(job.owner, FinishInOrderRecord(policy)) }
            }) continue
        store.clearClientOrder(request)
    }
}

/** The job a typed client's request names in its complete [inventory]: by v1 hash, or by any full topic it asked for. */
internal fun protocolOrderJob(
    operations: io.github.gamesbyian.chunks.rpc.ClientOperations,
    inventory: List<io.github.gamesbyian.chunks.rpc.ClientTorrent>, request: String
): OrderRequestJob? {
    val row = inventory.singleOrNull { row ->
        val full = row.reportedBep52
        if (full == null) row.hash.equals(request, true)
        else full.receiptHash == request || full.identity.v2 == request || full.identity.v1 == request
    } ?: return null
    val full = row.reportedBep52
    return OrderRequestJob(full?.receiptHash ?: row.hash) {
        (if (full == null) operations.files(row.hash)
        else (operations.client as? io.github.gamesbyian.chunks.rpc.QBittorrentClient)?.reportedOrderFiles(full))
            ?.map(io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort::asPlannerFile)
    }
}

/** The same for one rTorrent session, whose magnets list a single placeholder file until metadata arrives. */
internal suspend fun rTorrentOrderJob(remote: RTorrentRemote, listed: Set<String>, request: String): OrderRequestJob? {
    if (request !in listed && remote.confirmedAbsentExactHash(request)) return null
    return OrderRequestJob(request) {
        if (remote.readMetadataPending(request) == true) null
        else remote.listFiles(request).takeUnless { it.size == 1 && it.single().path.endsWith(".meta") }
            ?.let(::remoteFilesAsLocal)
    }
}

/** The same option for a saved Transmission, qBittorrent or Deluge client, over the shared operations. */
internal suspend fun enableClientFinishInOrderAfterAdd(
    context: android.content.Context, operations: io.github.gamesbyian.chunks.rpc.ClientOperations,
    profileId: String, hash: String, arranged: AddFinishOrder? = null
): String {
    val store = FinishInOrderStore(context, FinishInOrderScopes.protocol(profileId))
    return enableServerFinishInOrderAfterAdd(store, hash, arranged,
        readFiles = { operations.files(hash).map(io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort::asPlannerFile) },
        step = {
            stepClientFinishInOrder(operations, operations.session().filePriorities, store, hash,
                environment = profileId)
        })
}

/** The same option for one v2 or hybrid qBittorrent registration this Add verified. */
internal suspend fun enableReportedFinishInOrderAfterAdd(
    context: android.content.Context, client: io.github.gamesbyian.chunks.rpc.QBittorrentClient, profileId: String,
    registration: io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity, ownerCurrent: () -> Boolean,
    arranged: AddFinishOrder? = null
): String {
    val store = FinishInOrderStore(context, FinishInOrderScopes.protocol(profileId))
    return enableServerFinishInOrderAfterAdd(store, registration.receiptHash, arranged,
        readFiles = {
            requireNotNull(client.reportedOrderFiles(registration))
                .map(io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort::asPlannerFile)
        },
        step = {
            withContext(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence(ownerCurrent)) {
                stepReportedFinishInOrder(client, registration, store, ownerCurrent, profileId)
            }
        })
}

private suspend fun enableServerFinishInOrderAfterAdd(
    store: FinishInOrderStore, hash: String, arranged: AddFinishOrder?,
    readFiles: suspend () -> List<LocalTransferFile>,
    step: suspend () -> FinishInOrderRunner.Step?
): String {
    // Cancellation is not an unreadable file list: it must stop the Add
    // continuation, never become a note that still allows Start.
    val asLocal = try { readFiles() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { return tr("remote_finish_in_order_panel.finish_in_order_was_not_set_up",
            "Finish in Order was not set up: the remote client's file list could not be read.") }
    val plan = AddFinishOrder.plan(asLocal, arranged)
    val policy = plan.policy ?: return plan.refusal ?: AddFinishOrder.NO_ORDER
    if (!FinishInOrderController.exclusive { withContext(Dispatchers.IO) { store.save(hash, FinishInOrderRecord(policy)) } })
        return tr("remote_finish_in_order_panel.finish_in_order_could_not_be_saved",
            "Finish in Order could not be saved; priorities are unchanged.")
    // A cancelled priority step may have dispatched a write; propagate it as
    // cancellation (uncertain), not as an ordinary unconfirmed first change.
    val applied = try { step() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { null }
    return when (applied) {
        is FinishInOrderRunner.Step.Applied, is FinishInOrderRunner.Step.Idle ->
            tr("common.finish_in_order_is_on_for_files", "Finish in Order is on for {orderCount} files.", policy.order.size)
        is FinishInOrderRunner.Step.Suspended -> tr("common.finish_in_order_is_paused",
            "Finish in Order is paused: {suspendedReason}",
            applied.record.shownSuspension())
        else -> tr("remote_finish_in_order_panel.finish_in_order_is_saved_the_remote",
            "Finish in Order is saved; the remote client did not confirm its first change. Check the transfer before relying on it.")
    }
}

/**
 * Finish in Order for one rTorrent transfer. rTorrent offers only off/normal/
 * high, so the current file is High and the rest stay Normal; it advances
 * only while Chunks is open and connected to this account.
 */
@Composable
internal fun RemoteFinishInOrderPanel(
    remote: RTorrentRemote,
    transfer: RemoteTransfer,
    scope: String,
    files: List<RemoteFile>,
    stale: Boolean,
    onMutationStarted: () -> Boolean,
    onSettled: () -> Unit
) {
    if (!Regex("[0-9a-fA-F]{40}").matches(transfer.hash)) return
    ClientOrderWaiting(transfer.hash, scope)
    if (files.size < 2) return
    val asLocal = remember(files) { remoteFilesAsLocal(files) }
    ServerFinishInOrderPanel(
        hash = transfer.hash, scope = scope, asLocal = asLocal, stale = stale,
        supportsCategoryAdds = true,
        intro = tr("remote_finish_in_order_panel.on_rtorrent_the_current_file_gets_high",
            "On rTorrent the current file gets High and the rest stay Normal. The remote client only moves on while Chunks is open " +
            "and connected to this account."),
        isActive = { index -> files.getOrNull(index)?.priority == 2 },
        twoBands = true,
        step = { store -> stepRemoteFinishInOrder(remote, store, transfer.hash) },
        onMutationStarted = onMutationStarted, onSettled = onSettled)
}

/**
 * Finish in Order controls for one server-side transfer (rTorrent or any
 * shared-port client). Every policy edit is serialized with the runner; each
 * write is one guarded, verified step and is never retried.
 */
@Composable
internal fun ServerFinishInOrderPanel(
    hash: String,
    scope: String,
    /** The transfer's files in the planner's terms. */
    asLocal: List<LocalTransferFile>,
    stale: Boolean,
    /** Shown before the order review: how this client's levels and advancing work. */
    intro: String,
    /** True for the file the client currently has at its highest Finish in Order level. */
    isActive: (Int) -> Boolean,
    /** The client stores no distinct Low, so no mode that promises Low is offered. */
    twoBands: Boolean,
    step: suspend (FinishInOrderStore) -> FinishInOrderRunner.Step?,
    onMutationStarted: () -> Boolean,
    mutationCurrent: () -> Boolean = { true },
    supportsCategoryAdds: Boolean = false,
    onSettled: () -> Unit
) {
    if (asLocal.size < 2) return
    val context = LocalContext.current
    val coroutines = rememberCoroutineScope()
    val store = remember(scope) { FinishInOrderStore(context, scope) }
    var record by remember(hash, scope) { mutableStateOf<FinishInOrderRecord?>(null) }
    var reviewLoaded by remember(hash, scope) { mutableStateOf(false) }
    var reviewing by remember(hash, scope) { mutableStateOf(false) }
    var working by remember(hash, scope) { mutableStateOf(false) }
    var message by remember(hash, scope) { mutableStateOf<String?>(null) }
    val names = remember(asLocal) { asLocal.associate { it.index to it.path } }
    LaunchedEffect(hash, scope, asLocal) {
        record = withContext(Dispatchers.IO) { store.get(hash) }
        reviewLoaded = true
    }

    fun act(block: suspend () -> String?) {
        coroutines.launchMutation(
            admit = {
                onMutationStarted().also {
                    if (!it) message = tr("remote_finish_in_order_panel.another_remote_change_is_still_settling_try",
                        "Another remote change is still settling. Try again after it finishes.")
                }
            },
            settle = {
                working = false
                onSettled()
            }
        ) {
            working = true
            message = try { block() } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                tr("remote_finish_in_order_panel.the_remote_client_did_not_confirm_this",
                    "The remote client did not confirm this change. Refresh before trying again; nothing is retried.")
            }
            record = withContext(Dispatchers.IO) { store.get(hash) }
        }
    }

    fun describe(step: FinishInOrderRunner.Step?): String? = when (step) {
        null, FinishInOrderRunner.Step.NotObservable -> tr("remote_finish_in_order_panel.the_remote_clients_file_list_could_not",
            "The remote client's file list could not be read; nothing changed.")
        is FinishInOrderRunner.Step.Applied -> tr("remote_finish_in_order_panel.file_priorities_updated_and_confirmed_by_the",
            "File priorities updated and confirmed by the remote client.")
        is FinishInOrderRunner.Step.Idle -> null
        is FinishInOrderRunner.Step.Reconciled -> tr("remote_finish_in_order_panel.the_last_interrupted_change_was_checked_nothing",
            "The last interrupted change was checked; nothing was repeated.")
        is FinishInOrderRunner.Step.Suspended -> step.record.shownSuspension()
        is FinishInOrderRunner.Step.StorageFailed ->
            if (step.record.pending.isNotEmpty())
                tr("remote_finish_in_order_panel.chunks_could_not_save_recovery_of_the",
                    "Chunks could not save recovery of the interrupted change. Its earlier outcome is still unresolved; nothing was " +
                    "repeated.")
            else tr("remote_finish_in_order_panel.chunks_could_not_save_its_change_journal",
                "Chunks could not save its change journal, so nothing changed.")
    }

    val current = record
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (current == null) {
            OrderNotFound(store, hash)
            if (!reviewing) OutlinedButton(onClick = { reviewing = true }, enabled = reviewLoaded && !stale && !working,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.finish_in_order", "Finish in Order…")) }
            else {
                val suggestion = remember(asLocal) { FinishInOrderPlanner.suggest(asLocal) }
                val initial = suggestion?.order ?: asLocal.filter { it.wanted }
                    .sortedByNaturalPath { it.path }.map { it.index }
                if (supportsCategoryAdds) FinishCategoryChoice(store, remember(asLocal) {
                    FinishOrderCategory.classify(asLocal.filter { it.sizeBytes > 0 }.map { it.path })
                }, !stale && !working)
                Text(intro, style = MaterialTheme.typography.bodySmall)
                if (initial.size >= 2) FinishInOrderReview(asLocal, initial, suggestion?.source, stale || working,
                    twoBands = twoBands,
                    onConfirm = { mode, order ->
                        reviewing = false
                        act {
                            val policy = FinishInOrderPlanner.policyFor(mode, asLocal, order)
                            val saved = FinishInOrderController.exclusive {
                                withContext(Dispatchers.IO) {
                                    mutationCurrent() && store.saveNew(hash, FinishInOrderRecord(policy))
                                }
                            }
                            if (!saved) tr("remote_finish_in_order_panel.chunks_could_not_save_finish_in_order",
                                "Chunks could not save Finish in Order. Nothing changed.")
                            else describe(step(store))
                        }
                    }, onCancel = { reviewing = false })
                else Text(tr("common.finish_in_order_needs_at_least_two", "Finish in Order needs at least two selected files."), style = MaterialTheme.typography.bodySmall)
            }
        } else {
            Text(tr("remote_finish_in_order_panel.advances_while_chunks_is_open_and_connected",
                "{finishInOrderStatus} Advances while Chunks is open and connected.",
                finishInOrderStatus(current, null, names)),
                style = MaterialTheme.typography.bodySmall)
            if (!current.finished && current.pending.isEmpty()) {
                if (current.suspendedReason == null) {
                    OutlinedButton(onClick = {
                        act {
                            val saved = FinishInOrderController.exclusive {
                                withContext(Dispatchers.IO) {
                                    store.get(hash) == current && mutationCurrent() &&
                                        store.update(hash, current.copy(suspendedReason = FINISH_ORDER_USER_PAUSE.english))
                                }
                            }
                            if (saved) tr("remote_finish_in_order_panel.scheduling_paused_existing_priorities_remain_in_place",
                                "Scheduling paused. Existing priorities remain in place.")
                            else tr("remote_finish_in_order_panel.the_schedule_changed_refresh_before_pausing",
                                "The schedule changed. Refresh before pausing.")
                        }
                    }, enabled = !stale && !working) { Text(tr("remote_finish_in_order_panel.pause_finish_in_order",
                        "Pause Finish in Order")) }
                } else if (current.suspendedReason == FINISH_ORDER_USER_PAUSE.english) {
                    Text(tr("remote_finish_in_order_panel.only_scheduling_is_paused_the_transfer_can",
                        "Only scheduling is paused. The transfer can keep downloading. Saved edits take effect after Resume."))
                    if (!reviewing) OutlinedButton({ reviewing = true }, enabled = !stale && !working) {
                        Text(tr("remote_finish_in_order_panel.edit_paused_order", "Edit paused order…"))
                    } else {
                        FinishInOrderReview(asLocal, current.policy.order.map { it.index }, null, stale || working,
                            initialMode = current.policy.mode, twoBands = twoBands, fixedMembers = true, confirmLabel = tr("remote_finish_in_order_panel.save_and_stay_paused",
                                "Save and stay paused"),
                            onCancel = { reviewing = false }, onConfirm = { mode, order ->
                                reviewing = false
                                act {
                                    val saved = FinishInOrderController.exclusive {
                                        withContext(Dispatchers.IO) {
                                            val next = pausedRemoteOrder(current, asLocal, mode, order)
                                            next != null && store.get(hash) == current && mutationCurrent() &&
                                                store.update(hash, next)
                                        }
                                    }
                                    if (saved) tr("remote_finish_in_order_panel.order_saved_scheduling_remains_paused",
                                        "Order saved. Scheduling remains paused.")
                                    else tr("remote_finish_in_order_panel.check_the_files_and_order_again_no",
                                        "Check the files and order again. No new priorities requested.")
                                }
                            })
                    }
                }
            }
            // The server reports no per-file completion here, so "up next" is the
            // order after the file it currently has at High; a finished file
            // chosen anyway is simply skipped by the next verified step.
            val order = current.policy.order.map { it.index }
            val activePosition = order.indexOfFirst(isActive).coerceAtLeast(0)
            val upNext = order.drop(activePosition + 1)
            if (current.pending.isEmpty() && current.suspendedReason == null && upNext.isNotEmpty()) {
                Text(tr("common.up_next", "Up next"), style = MaterialTheme.typography.labelLarge)
                var query by remember(scope, hash, upNext) { mutableStateOf("") }
                var page by remember(scope, hash, upNext, names, query) { mutableStateOf(0) }
                val matches = if (query.isBlank()) upNext else upNext.filter {
                    names[it]?.contains(query.trim(), ignoreCase = true) == true
                }
                if (upNext.size > 4) {
                    OutlinedTextField(value = query, onValueChange = { query = it },
                        label = { Text(tr("remote_finish_in_order_panel.find_a_later_file_by_path", "Find a later file by path")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text(if (matches.isEmpty()) tr("common.no_matching_files", "No matching files") else
                        tr("common.showing_of",
                            "Showing {page}–{minOf} of {matchesCount}",
                            page * 4 + 1, minOf(matches.size, page * 4 + 4), matches.size))
                    if (matches.size > 4) ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(onClick = { page = (page - 1).coerceAtLeast(0) }, enabled = page > 0,
                            modifier = place) { Text(tr("common.previous_files", "Previous files")) }
                        OutlinedButton(onClick = { page = (page + 1).coerceAtMost(matches.lastIndex / 4) }, enabled = page * 4 + 4 < matches.size,
                            modifier = place) { Text(tr("common.next_files", "Next files")) }
                    }
                }
                matches.drop(page * 4).take(4).forEach { index ->
                    val name = names[index] ?: tr("common.file", "file {index}", index + 1)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = {
                            act {
                                val saved = FinishInOrderController.exclusive {
                                    withContext(Dispatchers.IO) {
                                        val next = store.get(hash)?.takeIf { it == current }?.finishNext(index)
                                        next != null && mutationCurrent() && store.save(hash, next)
                                    }
                                }
                                if (!saved) tr("remote_finish_in_order_panel.this_file_could_not_be_moved_first",
                                    "This file could not be moved first now. Nothing changed.")
                                else describe(step(store))
                                    ?: tr("remote_finish_in_order_panel.is_next", "{name} is next.", name)
                            }
                        }, enabled = !stale && !working, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = tr("common.finish_next", "Finish {name} next", name) }) { Text(tr("common.finish_this_next",
                                "Finish this next")) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current.suspendedReason != null && !reviewing) Button(onClick = {
                    act {
                        val resumed = FinishInOrderController.exclusive {
                            withContext(Dispatchers.IO) {
                                store.get(hash) == current && mutationCurrent() &&
                                    store.update(hash, current.copy(suspendedReason = null))
                            }
                        }
                        if (!resumed) tr("common.chunks_could_not_save_the_change_nothing",
                            "Chunks could not save the change. Nothing changed.")
                        else describe(step(store))
                    }
                }, enabled = !stale && !working, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.resume", "Resume")) }
                OutlinedButton(onClick = {
                    coroutines.launch {
                        val removed = FinishInOrderController.exclusive { store.remove(hash) }
                        message = if (removed) tr("remote_finish_in_order_panel.finish_in_order_is_off_remote_file",
                            "Finish in Order is off. Remote file priorities were left as they are.")
                            else tr("remote_finish_in_order_panel.chunks_could_not_turn_finish_in_order",
                                "Chunks could not turn Finish in Order off. Try again.")
                        record = store.get(hash)
                    }
                }, enabled = !working, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.turn_off", "Turn off")) }
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

internal val FINISH_ORDER_USER_PAUSE = message("remote_finish_in_order_panel.finish_in_order_paused_by_you", "Finish in Order paused by you.")

internal fun FinishInOrderRecord.shownSuspension() = suspendedReason?.let { savedNoteText(it, FINISH_ORDER_USER_PAUSE) }

internal fun pausedRemoteOrder(record: FinishInOrderRecord, files: List<LocalTransferFile>,
                               mode: FinishInOrderPlanner.Mode, indices: List<Int>): FinishInOrderRecord? {
    if (record.suspendedReason != FINISH_ORDER_USER_PAUSE.english || record.pending.isNotEmpty() || record.finished ||
        mode == FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK || files.distinctBy { it.index }.size != files.size ||
        indices.size != record.policy.order.size || indices.distinct().size != indices.size) return null
    val existing = record.policy.order.associateBy { it.index }
    val live = files.associateBy { it.index }
    val order = indices.map { index ->
        val item = existing[index] ?: return null
        val file = live[index] ?: return null
        if (file.path != item.path || file.sizeBytes != item.sizeBytes) return null
        item
    }
    return record.reordered(record.policy.copy(order = order, mode = mode))
}

/** A magnet's choice still waiting for the client to report files, with its only cancel control. */
@Composable
internal fun ClientOrderWaiting(hash: String, scope: String) {
    val context = LocalContext.current.applicationContext
    val coroutines = rememberCoroutineScope()
    val store = remember(scope) { FinishInOrderStore(context, scope) }
    var request by remember(hash, scope) { mutableStateOf<String?>(null) }
    var failed by remember(hash, scope) { mutableStateOf(false) }
    LaunchedEffect(hash, scope) {
        val full = io.github.gamesbyian.chunks.model.TorrentIdentity.decode(hash)
        val names = setOfNotNull(hash.lowercase(java.util.Locale.ROOT), full?.v1, full?.v2)
        request = withContext(Dispatchers.IO) { store.clientOrderRequests().firstOrNull { it in names } }
    }
    val waiting = request ?: return
    Text(tr("remote_finish_in_order_panel.finish_in_order_will_be_set_up",
        "Finish in Order will be set up when this client reports the file list."))
    if (failed) Text(tr("remote_finish_in_order_panel.the_request_could_not_be_cancelled", "The request could not be cancelled."))
    OutlinedButton(onClick = {
        coroutines.launch {
            val cleared = withContext(Dispatchers.IO) { store.clearClientOrder(waiting) }
            if (cleared) request = null
            failed = !cleared
        }
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("remote_finish_in_order_panel.dont_set_up_finish_in_order",
        "Don’t set up Finish in Order")) }
}

/** Says once that a job's files arrived without a recognisable order, instead of dropping the request silently. */
@Composable
internal fun OrderNotFound(store: FinishInOrderStore, owner: String) {
    val coroutines = rememberCoroutineScope()
    var shown by remember(store, owner) { mutableStateOf(false) }
    LaunchedEffect(store, owner) { shown = withContext(Dispatchers.IO) { store.unordered(owner) } }
    if (!shown) return
    Text(tr("remote_finish_in_order_panel.finish_in_order_was_asked_for_but",
        "Finish in Order was asked for, but no episode or numbered order was found. Arrange one below, or dismiss this."),
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = {
        coroutines.launch { shown = !withContext(Dispatchers.IO) { store.setUnordered(owner, false) } }
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("remote_finish_in_order_panel.dismiss", "Dismiss")) }
}
