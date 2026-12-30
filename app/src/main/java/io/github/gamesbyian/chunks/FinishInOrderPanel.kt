package io.github.gamesbyian.chunks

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
    confirmLabel: String = "Start Finish in Order",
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
        FinishInOrderPlanner.OrderSource.EPISODES -> "Found an episode order. Check it before starting."
        FinishInOrderPlanner.OrderSource.FILENAMES -> "Found an order from numbered filenames. Check it before starting."
        null -> "Arrange the files in the order you want them finished."
    }, style = MaterialTheme.typography.bodySmall)
    Text("Chunks prioritizes the first unfinished file, then moves on once that file is verified. " +
        "Download order depends on available peers, so it's not guaranteed. " +
        "Skipped files stay skipped, and manual priority changes are respected.",
        style = MaterialTheme.typography.bodySmall)
    if (!twoBands) Column(Modifier.selectableGroup()) {
        (listOf(Mode.BALANCED to "Balanced: next file at Normal, the rest Low",
            Mode.FINISH_FIRST to "Finish first: everything after the current file Low") +
            (if (sequentialSupported) listOf(Mode.SEQUENTIAL_PLAYBACK to
                "Sequential Playback: Finish first, and fetch the current file's pieces from start to end " +
                    "so it can play sooner. Slower overall and less helpful to other peers.") else emptyList()))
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
        Text("These edits change the priority order only. Selected files outside it keep their own priorities.",
            style = MaterialTheme.typography.bodySmall)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (withSidecars != order) OutlinedButton(enabled = !busy, onClick = {
                order = withSidecars
                page = 0
            }, modifier = place) { Text("Put ${withSidecars.size - order.size} matching companion files before their videos") }
            if (withExtras != order) OutlinedButton(enabled = !busy, onClick = {
                order = withExtras
                page = 0
            }, modifier = place) { Text("Add ${withExtras.size - order.size} selected extras at the end") }
            if (order != initialOrder) OutlinedButton(enabled = !busy, onClick = {
                order = initialOrder
                page = 0
            }, modifier = place) { Text("Reset order edits") }
        }
    }
    if (pages > 1) Text("Order page ${page + 1} of $pages (${order.size} files)",
        style = MaterialTheme.typography.bodySmall)
    val displayedOrder = order
    order.drop(page * REVIEW_ROWS).take(REVIEW_ROWS).forEachIndexed { offset, index ->
        val position = page * REVIEW_ROWS + offset
        val name = byIndex[index]?.path ?: "File $index"
        Text("${position + 1}. $name", style = MaterialTheme.typography.bodyMedium)
        val folder = name.substringBeforeLast('/', "")
        if (folder.isNotEmpty() && order.take(position).none {
                byIndex[it]?.path?.substringBeforeLast('/', "") == folder
            }) {
            val grouped = FinishInOrderPlanner.folderFirst(files, order, index)
            if (grouped != order) OutlinedButton(enabled = !busy, onClick = {
                order = grouped
                page = 0
            }) { Text("Move folder to front · $folder") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                if (order == displayedOrder) order = displayedOrder.toMutableList().apply { add(position - 1, removeAt(position)) }
            }, enabled = !busy && position > 0,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics { contentDescription = "Move $name earlier" }) { Text("Earlier") }
            OutlinedButton(onClick = {
                if (order == displayedOrder) order = displayedOrder.toMutableList().apply { add(position + 1, removeAt(position)) }
            }, enabled = !busy && position < order.lastIndex,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics { contentDescription = "Move $name later" }) { Text("Later") }
            OutlinedButton(onClick = { moving = if (moving == index) null else index },
                enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .semantics { contentDescription = "Choose position for $name" }) {
                Text(if (moving == index) "Close" else "Move to…")
            }
        }
        if (moving == index) {
            var rank by remember(index) { mutableStateOf("") }
            val requested = rank.toIntOrNull()?.takeIf { it in 1..order.size }
            OutlinedTextField(value = rank, onValueChange = { value ->
                if (value.length <= 9 && value.all { it in '0'..'9' }) rank = value
            }, label = { Text("Position (1–${order.size})") }, singleLine = true,
                enabled = !busy, isError = rank.isNotEmpty() && requested == null,
                modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = {
                if (order != displayedOrder) return@OutlinedButton
                val target = (requested ?: return@OutlinedButton) - 1
                order = order.toMutableList().apply { add(target, removeAt(position)) }
                page = target / REVIEW_ROWS
                moving = null
            }, enabled = !busy && requested != null && requested != position + 1,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Move in draft") }
        }
    }
    if (pages > 1) ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { moving = null; page = (page - 1).coerceAtLeast(0) }, enabled = page > 0,
            modifier = place) { Text("Previous files") }
        OutlinedButton(onClick = { moving = null; page = (page + 1).coerceAtMost((order.size - 1) / REVIEW_ROWS) }, enabled = page < pages - 1,
            modifier = place) { Text("Next files") }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { if (order == displayedOrder && order.size in 2..FinishInOrderPlanner.MAX_FILES) onConfirm(mode, order) }, enabled = !busy && order.size in 2..FinishInOrderPlanner.MAX_FILES,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(confirmLabel) }
        OutlinedButton(onClick = onCancel,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Cancel") }
    }
}

/** Human status for one stored policy and its latest plan. */
internal fun finishInOrderStatus(
    record: FinishInOrderRecord,
    plan: FinishInOrderPlanner.Decision.Plan?,
    names: Map<Int, String>
): String = buildString {
    append(when (record.policy.mode) {
        Mode.BALANCED -> "Finish in Order (Balanced) is on. "
        Mode.FINISH_FIRST -> "Finish in Order (Finish first) is on. "
        Mode.SEQUENTIAL_PLAYBACK -> "Finish in Order (Sequential Playback) is on. "
    })
    when {
        record.suspendedReason != null -> append("Paused: ").append(record.suspendedReason)
        record.finished || plan?.finished == true ->
            append("Every file in the order is complete and hash-verified.")
        plan?.active != null -> {
            append("Now finishing: ").append(names[plan.active] ?: "file ${plan.active}").append('.')
            if (plan.activeBlocked) append(" Some of its pieces are not available from " +
                "connected peers, so the next available file is also High until they appear.")
        }
        else -> append("Waiting for the first verified status.")
    }
    if (record.pinned.isNotEmpty()) append(" ${record.pinned.size} file(s) keep the priority " +
        "you set by hand and are not managed.")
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
                else "The transfer changed. Reopen its files before trying again."
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                "Finish in Order could not confirm this change. Refresh the files before trying again."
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
            "Finish in Order will start once this transfer appears on your device."
        is FinishInOrderRunner.Step.Applied -> "File priorities updated and confirmed by the engine."
        is FinishInOrderRunner.Step.Idle -> null
        is FinishInOrderRunner.Step.Reconciled -> "Checked the interrupted change. Nothing was repeated."
        is FinishInOrderRunner.Step.Suspended -> step.record.suspendedReason
        is FinishInOrderRunner.Step.StorageFailed ->
            if (step.record.pending.isNotEmpty())
                "Couldn't save the interrupted change's recovery. Its earlier outcome is still unresolved; nothing was repeated."
            else "Couldn't save the pending change. File priorities weren't changed."
    }

    val current = record
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (current == null) {
            OrderNotFound(store, owner)
            if (!reviewing) {
                OutlinedButton(onClick = { reviewing = true }, enabled = !busy && !working,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Finish in Order…")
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
                    Text("Finish in Order needs at least two selected files.",
                        style = MaterialTheme.typography.bodySmall)
                } else FinishInOrderReview(files, initial, suggestion?.source, busy || working,
                    onConfirm = { mode, order ->
                        reviewing = false
                        act {
                            withContext(Dispatchers.IO) {
                                val policy = FinishInOrderPlanner.policyFor(mode, files, order)
                                if (!saveReviewed(null, FinishInOrderRecord(policy)))
                                    "Couldn't save Finish in Order. Nothing changed."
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
                    initialMode = current.policy.mode, confirmLabel = "Use this order", allowNewChoices = false,
                    sequentialSupported = true,
                    onConfirm = { mode, order ->
                        reviewing = false
                        act {
                            withContext(Dispatchers.IO) {
                                val saved = saveReviewed(current, current.reordered(
                                    FinishInOrderPlanner.policyFor(mode, files, order)))
                                if (!saved) "The order could not be changed now (an earlier change " +
                                    "is still unresolved, or saving failed). Nothing changed."
                                else describe(FinishInOrderController.stepNow(context, row))
                                    ?: "New order saved. Priorities follow it from the next check."
                            }
                        }
                    },
                    onCancel = { reviewing = false })
            }
            plan?.roles?.entries?.filter { it.value == FileRole.ACTIVE || it.value == FileRole.FALLBACK }
                ?.forEach { (index, role) ->
                    Text((if (role == FileRole.ACTIVE) "High: " else "High (fallback): ") +
                        (names[index] ?: "file $index"), style = MaterialTheme.typography.bodySmall)
                }
            // One-tap "Finish this next" for the files the order reaches soonest;
            // any other file can be moved first from the order review.
            val upNext = plan?.let { p ->
                current.policy.order.map { it.index }.filter { index ->
                    index != p.active && p.roles[index] != FileRole.DONE && p.roles[index] != FileRole.SKIPPED
                }.take(4)
            }.orEmpty()
            if (!reviewing && current.pending.isEmpty() && upNext.isNotEmpty()) {
                Text("Up next", style = MaterialTheme.typography.labelLarge)
                upNext.forEach { index ->
                    val name = names[index] ?: "file $index"
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = {
                            act {
                                withContext(Dispatchers.IO) {
                                    val saved = saveReviewed(current, current.finishNext(index))
                                    if (!saved) "This file could not be moved first now (an earlier change " +
                                        "is still unresolved, or saving failed). Nothing changed."
                                    else describe(FinishInOrderController.stepNow(context, row))
                                        ?: "$name is next. Priorities follow from the next check."
                                }
                            }
                        }, enabled = !busy && !working, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = "Finish $name next" }) { Text("Finish this next") }
                    }
                }
            }
            if (!reviewing && current.pending.isEmpty()) {
                OutlinedButton(onClick = { reviewing = true }, enabled = !busy && !working,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Change order or mode…")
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
                                    "Chunks could not save the change. Nothing changed."
                                else describe(FinishInOrderController.stepNow(context, row))
                            }
                        }
                    }, enabled = !busy && !working,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Resume") }
                }
                OutlinedButton(onClick = {
                    act {
                        withContext(Dispatchers.IO) {
                            FinishInOrderController.turnOff(context, row)
                                ?: "Turning off Finish in Order was not confirmed. Refresh the files and review the policy."
                        }
                    }
                }, enabled = !working,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Turn off") }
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
        Text(if (open) "Close file choices" else "Choose files for this order")
    }
    if (order.size !in 2..max) Text("Choose 2–$max files to use this order.")
    if (!open) return
    Text("In this order · ${order.size}. Files outside the order stay selected at their own priorities. " +
        "Skipped files stay skipped. Added files go to the end until you reorder them.")
    var query by remember { mutableStateOf("") }
    OutlinedTextField(query, { query = it.take(256) }, enabled = !busy, singleLine = true,
        label = { Text("Find a file to include or leave out") })
    val available = remember(files, query) {
        files.filter { it.wanted && it.priority > 0 && it.sizeBytes > 0 && it.path.contains(query, true) }
    }
    var start by remember(query) { mutableStateOf(0) }
    val first = start.coerceAtMost((available.lastIndex.coerceAtLeast(0) / 8) * 8)
    val end = minOf(first + 8, available.size)
    if (available.isEmpty()) Text("No matching selected files.")
    else Text("Files ${first + 1}–$end of ${available.size}")
    for (item in available.subList(first, end)) {
        val included = item.index in order
        Text("File ${item.index} · ${item.path}")
        OutlinedButton({
            change(if (included) order - item.index else order + item.index)
        }, button, enabled = !busy && (included || order.size < max)) {
            Text(if (included) "Leave file ${item.index} out of the order" else "Append file ${item.index} to the order")
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (first > 0) OutlinedButton({ start = first - 8 }, place) { Text("Previous file choices") }
        if (end < available.size) OutlinedButton({ start = end }, place) { Text("Next file choices") }
    }
}
