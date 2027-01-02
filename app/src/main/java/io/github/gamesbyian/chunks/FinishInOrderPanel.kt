package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import io.github.gamesbyian.chunks.model.sortedByNaturalPath
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.FileRole
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.FinishInOrderRunner
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Bounded so the review stays usable at 200% text; longer orders page. */
private const val REVIEW_ROWS = 12

/**
 * Pure presentation of the review list so its behaviour is testable without
 * storage or an engine. Reordering only edits this draft; nothing is applied
 * until the user confirms.
 */
@Composable
internal fun FinishInOrderReview(
    files: List<LocalTransferFile>,
    initialOrder: List<Int>,
    source: FinishInOrderPlanner.OrderSource?,
    busy: Boolean,
    onConfirm: (Mode, List<Int>) -> Unit,
    onCancel: () -> Unit,
    initialMode: Mode = Mode.BALANCED,
    confirmLabel: String = tr("finish_in_order_panel.start_finish_in_order", "Start Finish in Order"),
    /** Local engine only: rTorrent has no verified per-transfer equivalent. */
    sequentialSupported: Boolean = false,
    /**
     * The client stores no distinct Low (rTorrent, qBittorrent): Balanced and
     * Finish first set the same levels, so no mode choice that promises Low is shown.
     */
    twoBands: Boolean = false,
    fixedMembers: Boolean = false,
    allowNewChoices: Boolean = true
) {
    val byIndex = remember(files) { files.associateBy { it.index } }
    var order by remember(initialOrder) { mutableStateOf(initialOrder) }
    var mode by remember(initialMode) { mutableStateOf(initialMode) }
    var page by remember(initialOrder) { mutableStateOf(0) }
    var moving by remember(initialOrder, order) { mutableStateOf<Int?>(null) }
    val pages = (order.size + REVIEW_ROWS - 1) / REVIEW_ROWS

    Text(when (source) {
        FinishInOrderPlanner.OrderSource.EPISODES -> tr("finish_in_order_panel.found_an_episode_order_check_it_before",
            "Found an episode order. Check it before starting.")
        FinishInOrderPlanner.OrderSource.FILENAMES -> tr("finish_in_order_panel.found_an_order_from_numbered_filenames_check",
            "Found an order from numbered filenames. Check it before starting.")
        null -> tr("finish_in_order_panel.arrange_the_files_in_the_order_you", "Arrange the files in the order you want them finished.")
    }, style = MaterialTheme.typography.bodySmall)
    Text(tr("finish_in_order_panel.chunks_prioritizes_the_first_unfinished_file_then",
        "Chunks prioritizes the first unfinished file, then moves on once that file is verified. Download order depends on available " +
        "peers, so it's not guaranteed. Skipped files stay skipped, and manual priority changes are respected."),
        style = MaterialTheme.typography.bodySmall)
    if (!twoBands) Column(Modifier.selectableGroup()) {
        (listOf(Mode.BALANCED to tr("finish_in_order_panel.balanced_next_file_at_normal_the_rest",
            "Balanced: next file at Normal, the rest Low"),
            Mode.FINISH_FIRST to tr("finish_in_order_panel.finish_first_everything_after_the_current_file",
                "Finish first: everything after the current file Low")) +
            (if (sequentialSupported) listOf(Mode.SEQUENTIAL_PLAYBACK to
                tr("finish_in_order_panel.sequential_playback_finish_first_and_fetch_the",
                    "Sequential Playback: Finish first, and fetch the current file's pieces from start to end so it can play sooner. " +
                    "Slower overall and less helpful to other peers.")) else emptyList()))
            .forEach { (choice, label) ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = mode == choice, role = Role.RadioButton,
                        enabled = !busy, onClick = { mode = choice }),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton("FinishInOrderPanel.1", selected = mode == choice, onClick = null, modifier = Modifier.padding(end = 10.dp))
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                }
            }
    }
    if (!fixedMembers && allowNewChoices) {
        val displayed = order
        OrderMembers(files, displayed, busy) { revised ->
            if (order == displayed) {
                order = revised
                page = 0
            }
        }
    }
    val withSidecars = remember(files, order, fixedMembers) {
        if (fixedMembers) order else FinishInOrderPlanner.withCompanions(files, order, false)
    }
    val withExtras = remember(files, order, fixedMembers) {
        if (fixedMembers) order else FinishInOrderPlanner.withCompanions(files, order, true)
    }
    if (withSidecars != order || withExtras != order || order != initialOrder) {
        Text(tr("finish_in_order_panel.these_edits_change_the_priority_order_only",
            "These edits change the priority order only. Selected files outside it keep their own priorities."),
            style = MaterialTheme.typography.bodySmall)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (withSidecars != order) OutlinedButton(enabled = !busy, onClick = {
                order = withSidecars
                page = 0
            }, modifier = place) { Text(tr("finish_in_order_panel.put_matching_companion_files_before_their_videos",
                "Put {withSidecarsCount} matching companion files before their videos",
                withSidecars.size - order.size)) }
            if (withExtras != order) OutlinedButton(enabled = !busy, onClick = {
                order = withExtras
                page = 0
            }, modifier = place) { Text(tr("finish_in_order_panel.add_selected_extras_at_the_end",
                "Add {withExtrasCount} selected extras at the end",
                withExtras.size - order.size)) }
            if (order != initialOrder) OutlinedButton(enabled = !busy, onClick = {
                order = initialOrder
                page = 0
            }, modifier = place) { Text(tr("finish_in_order_panel.reset_order_edits", "Reset order edits")) }
        }
    }
    if (pages > 1) Text(tr("finish_in_order_panel.order_page_of_files",
        "Order page {page} of {pages} ({orderCount} files)",
        page + 1, pages, order.size),
        style = MaterialTheme.typography.bodySmall)
    val displayedOrder = order
    order.drop(page * REVIEW_ROWS).take(REVIEW_ROWS).forEachIndexed { offset, index ->
        val position = page * REVIEW_ROWS + offset
        val name = byIndex[index]?.path ?: tr("finish_in_order_panel.file", "File {index}", index)
        Text("${position + 1}. $name", style = MaterialTheme.typography.bodyMedium)
        val folder = name.substringBeforeLast('/', "")
        if (folder.isNotEmpty() && order.take(position).none {
                byIndex[it]?.path?.substringBeforeLast('/', "") == folder
            }) {
            val grouped = FinishInOrderPlanner.folderFirst(files, order, index)
            if (grouped != order) OutlinedButton(enabled = !busy, onClick = {
                order = grouped
                page = 0
            }) { Text(tr("finish_in_order_panel.move_folder_to_front", "Move folder to front · {folder}", folder)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                if (order == displayedOrder) order = displayedOrder.toMutableList().apply { add(position - 1, removeAt(position)) }
            }, enabled = !busy && position > 0,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics { contentDescription = tr("finish_in_order_panel.move_earlier", "Move {name} earlier", name) }) { Text(tr("finish_in_order_panel.earlier", "Earlier")) }
            OutlinedButton(onClick = {
                if (order == displayedOrder) order = displayedOrder.toMutableList().apply { add(position + 1, removeAt(position)) }
            }, enabled = !busy && position < order.lastIndex,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics { contentDescription = tr("finish_in_order_panel.move_later", "Move {name} later", name) }) { Text(tr("finish_in_order_panel.later", "Later")) }
            OutlinedButton(onClick = { moving = if (moving == index) null else index },
                enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics { contentDescription = tr("finish_in_order_panel.choose_position_for", "Choose position for {name}", name) }) {
                Text(if (moving == index) tr("common.close", "Close") else tr("finish_in_order_panel.move_to", "Move to…"))
            }
        }
        if (moving == index) {
            var rank by remember(index) { mutableStateOf("") }
            val requested = rank.toIntOrNull()?.takeIf { it in 1..order.size }
            OutlinedTextField(value = rank, onValueChange = { value ->
                if (value.length <= 9 && value.all { it in '0'..'9' }) rank = value
            }, label = { Text(tr("finish_in_order_panel.position_1", "Position (1–{orderCount})", order.size)) }, singleLine = true,
                enabled = !busy, isError = rank.isNotEmpty() && requested == null,
                modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = {
                if (order != displayedOrder) return@OutlinedButton
                val target = (requested ?: return@OutlinedButton) - 1
                order = order.toMutableList().apply { add(target, removeAt(position)) }
                page = target / REVIEW_ROWS
                moving = null
            }, enabled = !busy && requested != null && requested != position + 1,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("finish_in_order_panel.move_in_draft", "Move in draft")) }
        }
    }
    if (pages > 1) ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { moving = null; page = (page - 1).coerceAtLeast(0) }, enabled = page > 0,
            modifier = place) { Text(tr("common.previous_files", "Previous files")) }
        OutlinedButton(onClick = { moving = null; page = (page + 1).coerceAtMost((order.size - 1) / REVIEW_ROWS) }, enabled = page < pages - 1,
            modifier = place) { Text(tr("common.next_files", "Next files")) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { if (order == displayedOrder && order.size in 2..FinishInOrderPlanner.MAX_FILES) onConfirm(mode, order) }, enabled = !busy && order.size in 2..FinishInOrderPlanner.MAX_FILES,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(confirmLabel) }
        OutlinedButton(onClick = onCancel,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
    }
}

/** Human status for one stored policy and its latest plan. */
internal fun finishInOrderStatus(
    record: FinishInOrderRecord,
    plan: FinishInOrderPlanner.Decision.Plan?,
    names: Map<Int, String>
): String = buildString {
    append(when (record.policy.mode) {
        Mode.BALANCED -> tr("finish_in_order_panel.finish_in_order_balanced_is_on", "Finish in Order (Balanced) is on. ")
        Mode.FINISH_FIRST -> tr("finish_in_order_panel.finish_in_order_finish_first_is_on", "Finish in Order (Finish first) is on. ")
        Mode.SEQUENTIAL_PLAYBACK -> tr("finish_in_order_panel.finish_in_order_sequential_playback_is_on",
            "Finish in Order (Sequential Playback) is on. ")
    })
    when {
        record.suspendedReason != null -> append(tr("finish_in_order_panel.paused", "Paused: ")).append(record.shownSuspension())
        record.finished || plan?.finished == true ->
            append(tr("finish_in_order_panel.every_file_in_the_order_is_complete", "Every file in the order is complete and hash-verified."))
        plan?.active != null -> {
            append(tr("finish_in_order_panel.now_finishing", "Now finishing: ")).append(names[plan.active] ?: "file ${plan.active}").append('.')
            if (plan.activeBlocked) append(tr("finish_in_order_panel.some_of_its_pieces_are_not_available",
                " Some of its pieces are not available from connected peers, so the next available file is also High until they " +
                "appear."))
        }
        else -> append(tr("finish_in_order_panel.waiting_for_the_first_verified_status", "Waiting for the first verified status."))
    }
    if (record.pinned.isNotEmpty()) append(tr("finish_in_order_panel.file_s_keep_the_priority_you_set",
        " {pinnedCount} file(s) keep the priority you set by hand and are not managed.",
        record.pinned.size))
}

/**
 * Finish in Order for one local transfer: review/enable, live status, resume
 * after an uncertain change, and turn off. Turning off leaves the current
 * native priorities exactly as they are.
 */
@Composable
internal fun FinishInOrderPanel(
    infoHash: String,
    files: List<LocalTransferFile>,
    busy: Boolean,
    registration: LocalTransferStatus? = null,
    onPrioritiesChanged: () -> Unit
) {
    var observed by remember(infoHash, files) { mutableStateOf<LocalTransferStatus?>(null) }
    if (registration == null) LaunchedEffect(infoHash, files) {
        observed = withContext(Dispatchers.IO) { LocalEngineHolder.current()?.status(infoHash) }
    }
    val row = registration ?: observed ?: return
    if (row.infoHash != infoHash || localTransferKey(row) == null || row.nativeReviewToken.isBlank()) return
    androidx.compose.runtime.key(row.localRecordIdentity(), row.nativeReviewToken) {
        RegisteredFinishInOrderPanel(row, files, busy, onPrioritiesChanged)
    }
}

@Composable
private fun RegisteredFinishInOrderPanel(
    row: LocalTransferStatus,
    files: List<LocalTransferFile>,
    busy: Boolean,
    onPrioritiesChanged: () -> Unit
) {
    val infoHash = row.infoHash
    val owner = row.localRecordIdentity()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { FinishInOrderStore(context) }
    var record by remember(infoHash) { mutableStateOf<FinishInOrderRecord?>(null) }
    var plan by remember(infoHash) { mutableStateOf<FinishInOrderPlanner.Decision.Plan?>(null) }
    var reviewing by remember(infoHash) { mutableStateOf(false) }
    var working by remember(infoHash) { mutableStateOf(false) }
    var message by remember(infoHash) { mutableStateOf<String?>(null) }
    val names = remember(files) { files.associate { it.index to it.path.substringAfterLast('/') } }

    // Observation only: refresh the displayed plan while the panel is visible.
    LaunchedEffect(infoHash) {
        while (true) {
            val (stored, observed) = withContext(Dispatchers.IO) {
                val stored = store.get(owner)
                stored to stored?.let {
                    try { LocalEngineHolder.current()?.takeIf { it.registrationCurrent(row) }?.observeFinishInOrder(infoHash) }
                    catch (_: Exception) { null }
                }
            }
            record = stored
            plan = if (stored != null && observed != null) {
                FinishInOrderPlanner.plan(stored.policy, observed, stored.lastApplied, stored.pinned)
                    as? FinishInOrderPlanner.Decision.Plan
            } else null
            delay(5_000L)
        }
    }

    fun act(block: suspend () -> String?) {
        working = true
        scope.launch {
            message = try {
                if (withContext(Dispatchers.IO) { LocalEngineHolder.current()?.registrationCurrent(row) == true }) block()
                else tr("finish_in_order_panel.the_transfer_changed_reopen_its_files_before",
                    "The transfer changed. Reopen its files before trying again.")
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                tr("finish_in_order_panel.finish_in_order_could_not_confirm_this",
                    "Finish in Order could not confirm this change. Refresh the files before trying again.")
            }
            record = withContext(Dispatchers.IO) { store.get(owner) }
            working = false
            onPrioritiesChanged()
        }
    }

    suspend fun saveReviewed(expected: FinishInOrderRecord?, next: FinishInOrderRecord?): Boolean {
        val engine = LocalEngineHolder.current() ?: return false
        return next != null && FinishInOrderController.saveReviewed(engine, store, row, files, expected, next)
    }

    fun describe(step: FinishInOrderRunner.Step?): String? = when (step) {
        null, FinishInOrderRunner.Step.NotObservable ->
            tr("finish_in_order_panel.finish_in_order_will_start_once_this",
                "Finish in Order will start once this transfer appears on your device.")
        is FinishInOrderRunner.Step.Applied -> tr("finish_in_order_panel.file_priorities_updated_and_confirmed_by_the",
            "File priorities updated and confirmed by the engine.")
        is FinishInOrderRunner.Step.Idle -> null
        is FinishInOrderRunner.Step.Reconciled -> tr("finish_in_order_panel.checked_the_interrupted_change_nothing_was_repeated",
            "Checked the interrupted change. Nothing was repeated.")
        is FinishInOrderRunner.Step.Suspended -> step.record.shownSuspension()
        is FinishInOrderRunner.Step.StorageFailed ->
            if (step.record.pending.isNotEmpty())
                tr("finish_in_order_panel.couldnt_save_the_interrupted_changes_recovery_its",
                    "Couldn't save the interrupted change's recovery. Its earlier outcome is still unresolved; nothing was repeated.")
            else tr("finish_in_order_panel.couldnt_save_the_pending_change_file_priorities",
                "Couldn't save the pending change. File priorities weren't changed.")
    }

    val current = record
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (current == null) {
            OrderNotFound(store, owner)
            if (!reviewing) {
                OutlinedButton(onClick = { reviewing = true }, enabled = !busy && !working,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("common.finish_in_order", "Finish in Order…"))
                }
            } else {
                FinishCategoryChoice(store, remember(files) {
                    FinishOrderCategory.classify(files.filter { it.sizeBytes > 0 }.map { it.path })
                }, !busy && !working)
                val suggestion = remember(files) { FinishInOrderPlanner.suggest(files) }
                val fallback = remember(files) {
                    files.filter { it.wanted && it.sizeBytes > 0 }
                        .sortedByNaturalPath { it.path }
                        .map { it.index }
                }
                val initial = suggestion?.order ?: fallback
                if (initial.size < 2) {
                    Text(tr("common.finish_in_order_needs_at_least_two", "Finish in Order needs at least two selected files."),
                        style = MaterialTheme.typography.bodySmall)
                } else FinishInOrderReview(files, initial, suggestion?.source, busy || working,
                    onConfirm = { mode, order ->
                        reviewing = false
                        act {
                            withContext(Dispatchers.IO) {
                                val policy = FinishInOrderPlanner.policyFor(mode, files, order)
                                if (!saveReviewed(null, FinishInOrderRecord(policy)))
                                    tr("finish_in_order_panel.couldnt_save_finish_in_order_nothing_changed",
                                        "Couldn't save Finish in Order. Nothing changed.")
                                else describe(FinishInOrderController.stepNow(context, row))
                            }
                        }
                    },
                    onCancel = { reviewing = false }, sequentialSupported = true)
            }
        } else {
            Text(finishInOrderStatus(current, plan, names), style = MaterialTheme.typography.bodySmall)
            if (reviewing && current.pending.isEmpty()) {
                FinishInOrderReview(files, current.policy.order.map { it.index }, null, busy || working,
                    initialMode = current.policy.mode, confirmLabel = tr("common.use_this_order", "Use this order"), allowNewChoices = false,
                    sequentialSupported = true,
                    onConfirm = { mode, order ->
                        reviewing = false
                        act {
                            withContext(Dispatchers.IO) {
                                val saved = saveReviewed(current, current.reordered(
                                    FinishInOrderPlanner.policyFor(mode, files, order)))
                                if (!saved) tr("finish_in_order_panel.the_order_could_not_be_changed_now",
                                    "The order could not be changed now (an earlier change is still unresolved, or saving failed). " +
                                    "Nothing changed.")
                                else describe(FinishInOrderController.stepNow(context, row))
                                    ?: tr("finish_in_order_panel.new_order_saved_priorities_follow_it_from",
                                        "New order saved. Priorities follow it from the next check.")
                            }
                        }
                    },
                    onCancel = { reviewing = false })
            }
            plan?.roles?.entries?.filter { it.value == FileRole.ACTIVE || it.value == FileRole.FALLBACK }
                ?.forEach { (index, role) ->
                    Text((if (role == FileRole.ACTIVE) tr("finish_in_order_panel.high", "High: ") else tr("finish_in_order_panel.high_fallback", "High (fallback): ")) +
                        (names[index] ?: tr("common.file", "file {index}", index)), style = MaterialTheme.typography.bodySmall)
                }
            // One-tap "Finish this next" for the files the order reaches soonest;
            // any other file can be moved first from the order review.
            val upNext = plan?.let { p ->
                current.policy.order.map { it.index }.filter { index ->
                    index != p.active && p.roles[index] != FileRole.DONE && p.roles[index] != FileRole.SKIPPED
                }.take(4)
            }.orEmpty()
            if (!reviewing && current.pending.isEmpty() && upNext.isNotEmpty()) {
                Text(tr("common.up_next", "Up next"), style = MaterialTheme.typography.labelLarge)
                upNext.forEach { index ->
                    val name = names[index] ?: tr("common.file", "file {index}", index)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = {
                            act {
                                withContext(Dispatchers.IO) {
                                    val saved = saveReviewed(current, current.finishNext(index))
                                    if (!saved) tr("finish_in_order_panel.this_file_could_not_be_moved_first",
                                        "This file could not be moved first now (an earlier change is still unresolved, or saving " +
                                        "failed). Nothing changed.")
                                    else describe(FinishInOrderController.stepNow(context, row))
                                        ?: tr("finish_in_order_panel.is_next_priorities_follow_from_the_next",
                                            "{name} is next. Priorities follow from the next check.",
                                            name)
                                }
                            }
                        }, enabled = !busy && !working, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = tr("common.finish_next", "Finish {name} next", name) }) { Text(tr("common.finish_this_next",
                                "Finish this next")) }
                    }
                }
            }
            if (!reviewing && current.pending.isEmpty()) {
                OutlinedButton(onClick = { reviewing = true }, enabled = !busy && !working,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("finish_in_order_panel.change_order_or_mode", "Change order or mode…"))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current.suspendedReason != null) {
                    Button(onClick = {
                        act {
                            withContext(Dispatchers.IO) {
                                // Resume re-observes first; a kept journal is
                                // reconciled from readback, never replayed.
                                if (!saveReviewed(current, current.copy(suspendedReason = null)))
                                    tr("common.chunks_could_not_save_the_change_nothing",
                                        "Chunks could not save the change. Nothing changed.")
                                else describe(FinishInOrderController.stepNow(context, row))
                            }
                        }
                    }, enabled = !busy && !working,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.resume", "Resume")) }
                }
                OutlinedButton(onClick = {
                    act {
                        withContext(Dispatchers.IO) {
                            FinishInOrderController.turnOff(context, row)
                                ?: tr("finish_in_order_panel.turning_off_finish_in_order_was_not",
                                    "Turning off Finish in Order was not confirmed. Refresh the files and review the policy.")
                        }
                    }
                }, enabled = !working,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.turn_off", "Turn off")) }
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Only new policies can change membership. Editing a saved policy preserves all manual pins. */
@Composable
private fun OrderMembers(files: List<LocalTransferFile>, order: List<Int>, busy: Boolean,
                         change: (List<Int>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val max = FinishInOrderPlanner.MAX_FILES
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button, enabled = !busy) {
        Text(if (open) tr("finish_in_order_panel.close_file_choices", "Close file choices") else tr("finish_in_order_panel.choose_files_for_this_order", "Choose files for this order"))
    }
    if (order.size !in 2..max) Text(tr("finish_in_order_panel.choose_2_files_to_use_this_order",
        "Choose 2–{max} files to use this order.",
        max))
    if (!open) return
    Text(tr("finish_in_order_panel.in_this_order_files_outside_the_order",
        "In this order · {orderCount}. Files outside the order stay selected at their own priorities. Skipped files stay skipped. " +
        "Added files go to the end until you reorder them.",
        order.size))
    var query by remember { mutableStateOf("") }
    OutlinedTextField(query, { query = it.take(256) }, enabled = !busy, singleLine = true,
        label = { Text(tr("finish_in_order_panel.find_a_file_to_include_or_leave", "Find a file to include or leave out")) })
    val available = remember(files, query) {
        files.filter { it.wanted && it.priority > 0 && it.sizeBytes > 0 && it.path.contains(query, true) }
    }
    var start by remember(query) { mutableStateOf(0) }
    val first = start.coerceAtMost((available.lastIndex.coerceAtLeast(0) / 8) * 8)
    val end = minOf(first + 8, available.size)
    if (available.isEmpty()) Text(tr("finish_in_order_panel.no_matching_selected_files", "No matching selected files."))
    else Text(tr("finish_in_order_panel.files_of", "Files {first}–{end} of {availableCount}", first + 1, end, available.size))
    for (item in available.subList(first, end)) {
        val included = item.index in order
        Text(tr("finish_in_order_panel.file_2", "File {index} · {path}", item.index, item.path))
        OutlinedButton({
            change(if (included) order - item.index else order + item.index)
        }, button, enabled = !busy && (included || order.size < max)) {
            Text(if (included) tr("finish_in_order_panel.leave_file_out_of_the_order", "Leave file {index} out of the order", item.index) else tr("finish_in_order_panel.append_file_to_the_order",
                "Append file {index} to the order",
                item.index))
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (first > 0) OutlinedButton({ start = first - 8 }, place) { Text(tr("finish_in_order_panel.previous_file_choices",
            "Previous file choices")) }
        if (end < available.size) OutlinedButton({ start = end }, place) { Text(tr("finish_in_order_panel.next_file_choices",
            "Next file choices")) }
    }
}
