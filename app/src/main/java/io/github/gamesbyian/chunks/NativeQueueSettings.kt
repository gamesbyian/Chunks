package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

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
        Text(tr("native_queue_settings.queue", "{kind} · Queue", kind), style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> tr("native_queue_settings.changing_this_clients_queue_limit", "Changing this client's queue limit…")
            loading -> tr("native_queue_settings.reading_this_clients_queue_limits", "Reading this client's queue limits…")
            queue != null -> tr("native_queue_settings.queue_limits_confirmed_by_this_client", "Queue limits confirmed by this client.")
            else -> tr("native_queue_settings.could_not_confirm_queue_limits_for_this", "Could not confirm queue limits for this client.")
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = queue
        current?.let {
            CopyableClientSettingValues(editor, it.localActivity?.report() ?: queueLines(it),
                if (it.localActivity == null) tr("native_queue_settings.copy_queue_limits", "Copy queue limits") else tr("native_queue_settings.copy_queue_activity",
                    "Copy queue activity")) {
                queue === current && !loading && !applying
            }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        if (current != null && !loading && !applying) {
            if (current.localActivity != null && current.localActivity.managedImpact() == null) {
                Text(tr("native_queue_settings.editing_needs_a_running_session_and_up",
                    "Editing needs a running session and up to 20 identifiable automatic transfers without errors. Refresh after " +
                    "checking their status."))
            } else if (field == null) {
                NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.QUEUE)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableQueueSettings.capture(client, current),
                        transferLabel = tr("native_queue_settings.transfer_queue_limits", "Transfer queue limits"),
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableQueueSettings.review(client, current, key, value) != null },
                        onReview = { draft ->
                            PortableQueueSettings.review(client, current, draft.key, draft.value)?.let { (choice, target) ->
                                result = null
                                imported = target
                                editing = choice
                            }
                        }) { ownerCurrent() && queue === current && !loading && !applying && editing == null }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QueueField.entries.filter { ClientQueueEditor.present(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; imported = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_queue_settings.change",
                                "Change {queueFieldName}",
                                queueFieldName(candidate))) }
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
                                            !ownerCurrent() -> tr("native_queue_settings.the_client_changed_since_this_review",
                                                "the client changed since this review")
                                            queueActivity != null && (preview == null || readQueueActivity(queueActivity) != preview) ->
                                                tr("native_queue_settings.the_waiting_or_active_jobs_changed_since",
                                                    "the waiting or active jobs changed since this review")
                                            !ownerCurrent() -> tr("native_queue_settings.the_client_changed_since_this_review",
                                                "the client changed since this review")
                                            else -> null
                                        }
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    SettingEditOutcome.Uncertain(tr("common.the_clients_reply_was_lost_refresh_before",
                                        "The client's reply was lost; refresh before trying again"))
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
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("native_queue_settings.refresh_queue_limits",
                "Refresh queue limits")) }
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
                Text(tr("native_queue_settings.review_turning_off",
                    "Review turning {queueFieldName} {switch, select, yes {off} other {on}}",
                    queueFieldName(field), switch))
            }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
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
        if (threshold) Text(tr("native_queue_settings.choose_0_to",
            "Choose 0 to {thresholdRangeLast} {thresholdUnit}.",
            field.thresholdRange.last, field.thresholdUnit))
        val valid = proposed != null && ClientQueueEditor.representable(reviewed, field, proposed) == null
        OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(if (interval || threshold) 10 else 5) },
            label = { Text(if (threshold) tr("native_queue_settings.new",
                "New {queueFieldName} ({thresholdUnit})",
                queueFieldName(field), field.thresholdUnit)
                else if (interval) tr("native_queue_settings.new_stalled_interval_minutes", "New stalled interval (minutes)") else tr("native_queue_settings.new_transfers",
                    "New {queueFieldName} (transfers)",
                    queueFieldName(field))) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { target = proposed }, enabled = valid,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(if (interval) tr("native_queue_settings.review_interval",
                    "Review interval") else tr("common.review_limit",
                    "Review limit")) }
            if (ClientQueueEditor.storedSlots(reviewed, field) != null) {
                OutlinedButton(onClick = { target = QueueTarget.StoredSlots(requireNotNull(count)) },
                    enabled = valid && count != ClientQueueEditor.storedSlots(reviewed, field),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_queue_settings.review_saved_count_only",
                        "Review saved count only")) }
            }
            if (ClientQueueEditor.representable(reviewed, field, QueueTarget.Unlimited) == null) {
                OutlinedButton(onClick = { target = QueueTarget.Unlimited },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_unlimited", "Review unlimited")) }
            }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    } else {
        val value = when (chosen) {
            QueueTarget.Unlimited -> tr("common.unlimited_2", "unlimited")
            is QueueTarget.StoredSlots -> tr("native_queue_settings.unlimited_save_slots_for_later",
                "unlimited (save {chosenCount} slots for later)",
                chosen.count)
            is QueueTarget.Threshold -> "${chosen.count} ${field.thresholdUnit}"
            is QueueTarget.Minutes -> tr("native_queue_settings.minutes", "{chosenCount} minutes", chosen.count)
            is QueueTarget.Slots -> if (chosen.count == 0L) tr("native_queue_settings.0_transfers_waiting_ones_do_not_start",
                "0 transfers (waiting ones do not start by themselves)")
                else tr("native_queue_settings.transfer",
                    "{chosenCount} {chosenCount, plural, one {transfer} other {transfers}}",
                    chosen.count)
            is QueueTarget.Switch -> if (field == QueueField.EXEMPT_SLOW) {
                if (chosen.on) tr("native_queue_settings.on_slow_transfers_may_free_slots_for",
                    "on (slow transfers may free slots for waiting jobs)")
                else tr("native_queue_settings.off_slow_transfers_count_against_limits_and",
                    "off (slow transfers count against limits and may delay other jobs)")
            } else if (chosen.on) tr("native_queue_settings.on_the_active_limits_above_apply", "on (the active limits above apply)")
                else tr("native_queue_settings.off_download_and_seed_queues_will_no",
                    "off (download and seed queues will no longer limit activity)")
        }
        if (reviewed.localActivity != null) {
            Text(tr("native_queue_settings.set_the_on_this_device_to_this",
                "Set the {queueFieldName} on this device to {value}? This changes libtorrent’s automatic limit and saves it for " +
                "future sessions.",
                queueFieldName(field), value))
            val impact = reviewed.localActivity.managedImpact() ?: return
            if (impact.isNotEmpty()) {
                CopyableClientSettingValues(reviewed, listOf(
                    tr("native_queue_settings.requested", "Requested {queueFieldName} · {value}", queueFieldName(field), value),
                    tr("native_queue_settings.the_engine_may_pause_or_admit_any",
                        "The engine may pause or admit any of these {impactCount} automatic transfers. Order and timing can change.",
                        impact.size),
                    tr("native_queue_settings.manual_transfers_keep_their_current_management_manual",
                        "Manual transfers keep their current management. Manual Start can exceed these limits."),
                    if (reviewed.localActivity.ignoreSlow) tr("native_queue_settings.slow_jobs_may_be_exempt", "Slow jobs may be exempt.") else tr("native_queue_settings.slow_jobs_count",
                        "Slow jobs count.")
                ) + impact, tr("native_queue_settings.copy_queue_limit_review", "Copy queue limit review"), current = canCopy)
            } else Text(tr("native_queue_settings.all_transfers_are_manually_managed_none_will",
                "All {jobsCount} transfers are manually managed. None will start or pause now. Transfers will review manual Start " +
                "against these limits. Add does not displace jobs.",
                reviewed.localActivity.jobs.size))
        } else Text(tr("native_queue_settings.set_the_on_to_this_changes_the",
            "Set the {queueFieldName} on {label} to {value}? This changes the client itself and applies to every transfer on it, not " +
            "only those added with Chunks.",
            queueFieldName(field), label, value))
        if (field.thresholdKey != null) {
            Text(tr("native_queue_settings.after_the_startup_grace_period_transfers_below",
                "After the startup grace period, transfers below the speed thresholds may stop counting against active limits when " +
                "the exemption is on. These settings do not cap transfer speeds."))
            if (requireNotNull(reviewed.thresholds[field]) !in field.thresholdRange)
                Text(tr("native_queue_settings.the_current_value_exceeds_the_range_chunks",
                    "The current value exceeds the range Chunks can restore. Restore it in qBittorrent if needed."))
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
                reading -> Text(tr("native_queue_settings.reading_current_waiting_and_active_jobs",
                    "Reading current waiting and active jobs…"))
                lines == null -> Text(tr("native_queue_settings.could_not_confirm_this_clients_waiting_and",
                    "Could not confirm this client's waiting and active jobs. Go back and review again."))
                else -> CopyableClientSettingValues(requireNotNull(observed), listOf(tr("native_queue_settings.queue_review_for",
                    "Queue review for {label}",
                    label), tr("native_queue_settings.requested_limit",
                    "Requested limit · {value}",
                    value)) + lines,
                    tr("native_queue_settings.copy_queue_limit_review", "Copy queue limit review")) { canCopy() && preview === observed }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen, observed) }, enabled = queueActivity == null || lines != null,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_change", "Apply change")) }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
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
    if (field == QueueField.CHECKING) return tr("native_queue_settings.choose_1_to_10_000_checks_or",
        "Choose 1 to 10,000 checks{unlimited, select, yes { or unlimited} other {}}.",
        unlimited)
    return if (ClientQueueEditor.representable(queue, field, QueueTarget.Slots(0)) == null)
        tr("native_queue_settings.choose_1_to_10_000_slots_zero",
            "Choose 1 to 10,000 slots, zero for no automatic slots, or unlimited. With zero, waiting transfers in this group do not " +
            "start by themselves.")
    else tr("native_queue_settings.choose_1_to_10_000_slots_or", "Choose 1 to 10,000 slots or unlimited. This client does not take zero.")
}

internal fun queueLines(queue: NativeQueue): List<String> = buildList {
    queue.queueing?.let { add(if (it) tr("native_queue_settings.queueing_on", "Queueing on") else tr("native_queue_settings.queueing_off_these_limits_are_not_applied",
        "Queueing off: these limits are not applied")) }
    fun line(name: String, limit: NativeQueue.Limit) = when {
        limit.limited -> "$name · ${limit.slots}"
        limit.slots > 0 -> tr("native_queue_settings.unlimited_saved", "{name} · unlimited (saved {slots})", name, limit.slots)
        else -> "$name · unlimited"
    }
    add(line(tr("common.active_downloads", "Active downloads"), queue.downloads))
    add(line(tr("common.active_seeds", "Active seeds"), queue.seeds))
    queue.total?.let { add(line(tr("common.all_active_transfers", "All active transfers"), it)) }
    queue.exemptSlow?.let { add(tr("native_queue_settings.slow_transfer_exemption_on",
        "Slow transfer exemption · {value, select, yes {On} other {Off}}",
        it)) }
    queue.thresholds.forEach { (field, count) -> add("${queueFieldName(field)} · $count ${field.thresholdUnit}") }
    queue.stalledMinutes?.let { add(tr("native_queue_settings.stalled_interval_minutes", "Stalled interval · {value} minutes", it)) }
    queue.checking?.let { add(line(tr("native_queue_settings.checking_at_once", "Checking at once"), it)) }
}

internal fun queueFieldName(field: QueueField): String = when (field) {
    QueueField.DOWNLOADS -> tr("native_queue_settings.active_download_limit", "active download limit")
    QueueField.SEEDS -> tr("native_queue_settings.active_seed_limit", "active seed limit")
    QueueField.TOTAL -> tr("native_queue_settings.overall_active_limit", "overall active limit")
    QueueField.QUEUEING -> tr("native_queue_settings.queueing", "queueing")
    QueueField.EXEMPT_SLOW -> tr("native_queue_settings.slow_transfer_exemption", "slow transfer exemption")
    QueueField.SLOW_DOWNLOAD -> tr("native_queue_settings.slow_download_threshold", "slow download threshold")
    QueueField.SLOW_UPLOAD -> tr("native_queue_settings.slow_upload_threshold", "slow upload threshold")
    QueueField.SLOW_SECONDS -> tr("native_queue_settings.slow_transfer_startup_grace_period", "slow transfer startup grace period")
    QueueField.STALLED_MINUTES -> tr("native_queue_settings.stalled_interval", "stalled interval")
    QueueField.CHECKING -> tr("native_queue_settings.checking_limit", "checking limit")
}

private fun queueOutcomeText(name: String, outcome: SettingEditOutcome<NativeQueue>): String = when (outcome) {
    is SettingEditOutcome.Verified -> tr("common.changed_the_client_now_reports_the_new",
        "Changed: the client now reports the new {name}.",
        name)
    is SettingEditOutcome.Unchanged -> tr("common.no_change_sent_the_client_already_reports",
        "No change sent: the client already reports that {name}.",
        name)
    is SettingEditOutcome.ChangedSinceReview ->
        tr("native_queue_settings.no_change_sent_the_clients_queue_changed",
            "No change sent: the client's queue changed since you reviewed it. Check the current values.")
    is SettingEditOutcome.Refused -> tr("common.no_change_sent", "No change sent: {removeSuffix}.", outcome.reason.removeSuffix("."))
    is SettingEditOutcome.Pending ->
        tr("common.the_client_accepted_the_request_but_does",
            "The client accepted the request but does not yet report exactly the new {name}. Check before trying again.",
            name)
    is SettingEditOutcome.Uncertain ->
        tr("common.not_confirmed_the_client_may_have_changed",
            "Not confirmed: the client may have changed the {name}. Check the current values before trying again.",
            name)
}
