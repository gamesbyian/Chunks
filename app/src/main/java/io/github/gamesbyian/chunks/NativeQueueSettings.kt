package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.QueueLimitActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Client-wide active-transfer queue limits: a separate fresh read, and one reviewed change at a
 * time through [ClientQueueEditor]. Nothing is shown or offered when the client has no queue.
 */
@Composable
internal fun NativeQueueSettings(label: String, kind: String, editor: ClientQueueEditor,
    queueActivity: (suspend () -> QueueLimitActivity?)? = null, ownerCurrent: () -> Boolean = { true },
    load: suspend () -> NativeQueue?) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var queue by remember(editor) { mutableStateOf<NativeQueue?>(null) }
    var editing by remember(editor) { mutableStateOf<QueueField?>(null) }
    var imported by remember(editor) { mutableStateOf<QueueTarget?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    LaunchedEffect(editor, refresh) {
        loading = true
        queue = null
        try {
            queue = withTimeoutOrNull(45_000) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            queue = null // The reply may contain private account information.
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$kind · Queue", style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> "Changing this client's queue limit…"
            loading -> "Reading this client's queue limits…"
            queue != null -> "Queue limits confirmed by this client."
            else -> "Could not confirm queue limits for this client."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = queue
        current?.let {
            CopyableClientSettingValues(editor, it.localActivity?.report() ?: queueLines(it),
                if (it.localActivity == null) "Copy queue limits" else "Copy queue activity") {
                queue === current && !loading && !applying
            }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        if (current != null && !loading && !applying) {
            if (current.localActivity != null && current.localActivity.managedImpact() == null) {
                Text("Editing needs a running session and up to 20 identifiable automatic transfers without errors. Refresh after checking their status.")
            } else if (field == null) {
                PortableQueueSettings.client(kind)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableQueueSettings.capture(current),
                        transferLabel = "Transfer queue limits",
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableQueueSettings.review(current, key, value) != null },
                        onReview = { draft ->
                            PortableQueueSettings.review(current, draft.key, draft.value)?.let { (choice, target) ->
                                result = null
                                imported = target
                                editing = choice
                            }
                        }) { ownerCurrent() && queue === current && !loading && !applying && editing == null }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QueueField.entries.filter { ClientQueueEditor.present(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; imported = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${queueFieldName(candidate)}") }
                    }
                }
            } else {
                QueueEditReview(label, current, field, imported, queueActivity,
                    canCopy = { queue === current && editing == field && !loading && !applying },
                    onCancel = { editing = null }) { target, preview ->
                    if (!applying && queue === current && editing == field) {
                        applying = true
                        scope.launch {
                            try {
                                val outcome = try {
                                    editor.apply(current, field, target) {
                                        when {
                                            !ownerCurrent() -> "the client changed since this review"
                                            queueActivity != null && (preview == null || readQueueActivity(queueActivity) != preview) ->
                                                "the waiting or active jobs changed since this review"
                                            !ownerCurrent() -> "the client changed since this review"
                                            else -> null
                                        }
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    SettingEditOutcome.Uncertain("The client's reply was lost; refresh before trying again")
                                }
                                result = queueOutcomeText(queueFieldName(field), outcome)
                            } finally {
                                editing = null
                                applying = false
                                refresh++
                            }
                        }
                    }
                }
            }
        }
        OutlinedButton(onClick = {
            editing = null
            result = null
            queue = null
            loading = true
            refresh++
        }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh queue limits") }
    }
}

@Composable
private fun QueueEditReview(
    label: String, reviewed: NativeQueue, field: QueueField, imported: QueueTarget?,
    queueActivity: (suspend () -> QueueLimitActivity?)?, canCopy: () -> Boolean,
    onCancel: () -> Unit, onApply: (QueueTarget, QueueLimitActivity?) -> Unit
) {
    var draft by remember(field) { mutableStateOf("") }
    var target by remember(field, imported) { mutableStateOf(imported) }
    val chosen = target
    val switch = ClientQueueEditor.switchOf(reviewed, field)
    if (chosen == null && switch != null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { target = QueueTarget.Switch(!switch) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Review turning ${queueFieldName(field)} ${if (switch) "off" else "on"}")
            }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    } else if (chosen == null) {
        queueZeroMeaning(reviewed, field)?.let { Text(it) }
        val count = draft.toLongOrNull()
        val interval = field == QueueField.STALLED_MINUTES
        val threshold = field.thresholdKey != null
        val proposed = count?.let {
            when {
                threshold -> QueueTarget.Threshold(it)
                interval -> QueueTarget.Minutes(it)
                else -> QueueTarget.Slots(it)
            }
        }
        if (threshold) Text("Choose 0 to ${field.thresholdRange.last} ${field.thresholdUnit}.")
        val valid = proposed != null && ClientQueueEditor.representable(reviewed, field, proposed) == null
        OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(if (interval || threshold) 10 else 5) },
            label = { Text(if (threshold) "New ${queueFieldName(field)} (${field.thresholdUnit})"
                else if (interval) "New stalled interval (minutes)" else "New ${queueFieldName(field)} (transfers)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { target = proposed }, enabled = valid,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(if (interval) "Review interval" else "Review limit") }
            if (ClientQueueEditor.storedSlots(reviewed, field) != null) {
                OutlinedButton(onClick = { target = QueueTarget.StoredSlots(requireNotNull(count)) },
                    enabled = valid && count != ClientQueueEditor.storedSlots(reviewed, field),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review saved count only") }
            }
            if (ClientQueueEditor.representable(reviewed, field, QueueTarget.Unlimited) == null) {
                OutlinedButton(onClick = { target = QueueTarget.Unlimited },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review unlimited") }
            }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    } else {
        val value = when (chosen) {
            QueueTarget.Unlimited -> "unlimited"
            is QueueTarget.StoredSlots -> "unlimited (save ${chosen.count} slots for later)"
            is QueueTarget.Threshold -> "${chosen.count} ${field.thresholdUnit}"
            is QueueTarget.Minutes -> "${chosen.count} minutes"
            is QueueTarget.Slots -> if (chosen.count == 0L) "0 transfers (waiting ones do not start by themselves)"
                else "${chosen.count} ${if (chosen.count == 1L) "transfer" else "transfers"}"
            is QueueTarget.Switch -> if (field == QueueField.EXEMPT_SLOW) {
                if (chosen.on) "on (slow transfers may free slots for waiting jobs)"
                else "off (slow transfers count against limits and may delay other jobs)"
            } else if (chosen.on) "on (the active limits above apply)"
                else "off (download and seed queues will no longer limit activity)"
        }
        if (reviewed.localActivity != null) {
            Text("Set the ${queueFieldName(field)} on this device to $value? This changes libtorrent’s automatic limit and saves it for future sessions.")
            val impact = reviewed.localActivity.managedImpact() ?: return
            if (impact.isNotEmpty()) {
                CopyableClientSettingValues(reviewed, listOf(
                    "Requested ${queueFieldName(field)} · $value",
                    "The engine may pause or admit any of these ${impact.size} automatic transfers. Order and timing can change.",
                    "Manual transfers keep their current management. Manual Start can exceed these limits.",
                    if (reviewed.localActivity.ignoreSlow) "Slow jobs may be exempt." else "Slow jobs count."
                ) + impact, "Copy queue limit review", current = canCopy)
            } else Text("All ${reviewed.localActivity.jobs.size} transfers are manually managed. None will start or pause now. Transfers will review manual Start against these limits. Add does not displace jobs.")
        } else Text("Set the ${queueFieldName(field)} on $label to $value? This changes the client itself and applies to " +
            "every transfer on it, not only those added with Chunks.")
        if (field.thresholdKey != null) {
            Text("After the startup grace period, transfers below the speed thresholds may stop counting " +
                "against active limits when the exemption is on. These settings do not cap transfer speeds.")
            if (requireNotNull(reviewed.thresholds[field]) !in field.thresholdRange)
                Text("The current value exceeds the range Chunks can restore. Restore it in qBittorrent if needed.")
        }
        var preview by remember(chosen, reviewed, queueActivity) { mutableStateOf<QueueLimitActivity?>(null) }
        var reading by remember(chosen, reviewed, queueActivity) { mutableStateOf(queueActivity != null) }
        LaunchedEffect(chosen, reviewed, queueActivity) {
            if (queueActivity != null) preview = readQueueActivity(queueActivity)
            reading = false
        }
        val observed = preview
        val lines = observed?.preview(field, chosen, reviewed)
        if (queueActivity != null) {
            when {
                reading -> Text("Reading current waiting and active jobs…")
                lines == null -> Text("Could not confirm this client's waiting and active jobs. Go back and review again.")
                else -> CopyableClientSettingValues(requireNotNull(observed), listOf("Queue review for $label", "Requested limit · $value") + lines,
                    "Copy queue limit review") { canCopy() && preview === observed }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen, observed) }, enabled = queueActivity == null || lines != null,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

private suspend fun readQueueActivity(read: suspend () -> QueueLimitActivity?): QueueLimitActivity? = try {
    withTimeoutOrNull(20_000) { read() }
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    null
}

/** F02.06: what zero does differs by client, so the editor says it before a number is typed. */
internal fun queueZeroMeaning(queue: NativeQueue, field: QueueField): String? {
    if (field.isSwitch || field.thresholdKey != null || field == QueueField.STALLED_MINUTES) return null
    val unlimited = ClientQueueEditor.representable(queue, field, QueueTarget.Unlimited) == null
    if (field == QueueField.CHECKING) return "Choose 1 to 10,000 checks${if (unlimited) " or unlimited" else ""}."
    return if (ClientQueueEditor.representable(queue, field, QueueTarget.Slots(0)) == null)
        "Choose 1 to 10,000 slots, zero for no automatic slots, or unlimited. With zero, waiting transfers in this group do not start by themselves."
    else "Choose 1 to 10,000 slots or unlimited. This client does not take zero."
}

internal fun queueLines(queue: NativeQueue): List<String> = buildList {
    queue.queueing?.let { add(if (it) "Queueing on" else "Queueing off: these limits are not applied") }
    fun line(name: String, limit: NativeQueue.Limit) = when {
        limit.limited -> "$name · ${limit.slots}"
        limit.slots > 0 -> "$name · unlimited (saved ${limit.slots})"
        else -> "$name · unlimited"
    }
    add(line("Active downloads", queue.downloads))
    add(line("Active seeds", queue.seeds))
    queue.total?.let { add(line("All active transfers", it)) }
    queue.exemptSlow?.let { add("Slow transfer exemption · " + (if (it) "On" else "Off")) }
    queue.thresholds.forEach { (field, count) -> add("${queueFieldName(field)} · $count ${field.thresholdUnit}") }
    queue.stalledMinutes?.let { add("Stalled interval · $it minutes") }
    queue.checking?.let { add(line("Checking at once", it)) }
}

internal fun queueFieldName(field: QueueField): String = when (field) {
    QueueField.DOWNLOADS -> "active download limit"
    QueueField.SEEDS -> "active seed limit"
    QueueField.TOTAL -> "overall active limit"
    QueueField.QUEUEING -> "queueing"
    QueueField.EXEMPT_SLOW -> "slow transfer exemption"
    QueueField.SLOW_DOWNLOAD -> "slow download threshold"
    QueueField.SLOW_UPLOAD -> "slow upload threshold"
    QueueField.SLOW_SECONDS -> "slow transfer startup grace period"
    QueueField.STALLED_MINUTES -> "stalled interval"
    QueueField.CHECKING -> "checking limit"
}

private fun queueOutcomeText(name: String, outcome: SettingEditOutcome<NativeQueue>): String = when (outcome) {
    is SettingEditOutcome.Verified -> "Changed: the client now reports the new $name."
    is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that $name."
    is SettingEditOutcome.ChangedSinceReview ->
        "No change sent: the client's queue changed since you reviewed it. Check the current values."
    is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
    is SettingEditOutcome.Pending ->
        "The client accepted the request but does not yet report exactly the new $name. Check before trying again."
    is SettingEditOutcome.Uncertain ->
        "Not confirmed: the client may have changed the $name. Check the current values before trying again."
}
