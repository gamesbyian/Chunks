package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalCompletionAutomationOptions(openTransfers: (() -> Unit)?, openConnections: (() -> Unit)? = null) {
    val context = LocalContext.current.applicationContext
    val visible = remember(context, TransferPrivacyPolicyStore.revision) {
        LocalCompletionNotices.activityVisible(context)
    }
    if (!visible) {
        Text(tr("local_completion_automation_options.download_rules_and_their_activity_are_hidden",
            "Download rules and their activity are hidden by the device transfer privacy setting."))
        return
    }
SettingsCard {
    Text(tr("local_completion_automation_options.choose_a_running_device_download_in_transfers",
        "Choose a running device download in Transfers to preview a completion or error rule."))
    openTransfers?.let {
        OutlinedButton(onClick = it, modifier = Modifier.heightIn(min = 48.dp)) {
            GlyphLabel(R.drawable.chunks_glyph_add, tr("local_completion_automation_options.choose_a_download_for_a_new_rule",
                "Choose a download for a new rule"))
        }
    }
}
    SettingsCard { StandingDownloadNoticeOptions(context) }
    SettingsCard { MediaCompletionHandoffSection(deviceOnly = true) }
    if (openConnections != null) SettingsCard {
        Text(tr("local_completion_automation_options.rules_for_one_clients_finished_downloads_are",
            "Rules for one client's finished downloads are in that client's settings."))
        OutlinedButton(onClick = openConnections, modifier = Modifier.heightIn(min = 48.dp)) {
            GlyphLabel(R.drawable.chunks_glyph_connections, tr("common.client_settings", "Client settings"))
        }
    }
    SettingsCard { StandingFolderDeliverySection() }
    SettingsCard { RemoteStandingCopySection() }
    SettingsCard { DurableNoticeList(context) }
    SettingsCard { WeeklyReviewOptions() }
    val entries by LocalCompletionNotices.watches.centre.collectAsState()
    val active = entries.filter { it.outcome == LocalCompletionWatches.Outcome.WATCHING }
    val revision by LocalCompletionNotices.historyRevision.collectAsState()
    val scope = rememberCoroutineScope()
    val dates = remember(context) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var history by remember(context) { mutableStateOf<List<LocalCompletionHistoryStore.Receipt>?>(null) }
    var interruptions by remember(context) { mutableStateOf(emptyList<LocalCompletionHistoryStore.Checkpoint>()) }
    var reading by remember(context) { mutableStateOf(true) }
    var clearing by remember(context) { mutableStateOf(false) }
    var error by remember(context) { mutableStateOf<String?>(null) }
    var ruleReview by remember { mutableStateOf<LocalCompletionWatches.ActiveReview?>(null) }
    LaunchedEffect(context, revision) {
        history = withContext(Dispatchers.IO) { LocalCompletionNotices.readHistory(context) }
        interruptions = withContext(Dispatchers.IO) { LocalCompletionNotices.earlierWatches(context) }
        reading = false
    }

    SettingsCard {
    Text(tr("local_completion_automation_options.my_rules", "My rules"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    Text(tr("local_completion_automation_options.session_rules_can_each_post_once_during",
        "Session rules can each post once during the current app process. History shows recent anonymous results."))
    if (active.isEmpty()) Text(tr("local_completion_automation_options.no_active_session_rules", "No active session rules."))
    interruptions.firstOrNull()?.let { last ->
        Text(tr("local_completion_automation_options.earlier_session", "Earlier session · {datesFormat}", dates.format(Date(last.at))))
        Text(tr("local_completion_automation_options.rules_still_waiting_at_the_last_saved",
            "Rules still waiting at the last saved check: {lastCount}. Completion or delivery may have been missed. Session rules did " +
            "not resume. Check Transfers before enabling a new rule.",
            last.count))
    }
    CompletionRuleCheck(active)
    active.forEach { rule ->
        Text(tr("local_completion_automation_options.rule",
            "{activeName} (rule {id}). {detail}",
            rule.activeName ?: tr("local_completion_automation_options.completion_rule", "Completion rule"), rule.id, if (rule.onError) tr("local_completion_automation_options.waiting_for_a_retryable_engine_error",
            "Waiting for a retryable engine error.") else rule.outcome.description))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = {
                if (LocalCompletionNotices.activityVisible(context)) {
                    ruleReview = LocalCompletionNotices.watches.reviewRule(rule.id)
                }
            }, modifier = place) { Text(tr("local_completion_automation_options.review_rule", "Review rule {id}", rule.id)) }
            OutlinedButton(
                onClick = {
                    if (LocalCompletionNotices.activityVisible(context)) {
                        LocalCompletionNotices.watches.cancelRule(rule.id)
                        scope.launch(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
                    }
                },
                modifier = place
            ) { Text(tr("local_completion_automation_options.turn_off_rule", "Turn off rule {id}", rule.id)) }
        }
    }
    LocalCompletionTemplatePicker()
    }
    val reviewed = ruleReview
    val reviewedActive = reviewed != null && active.any { it.id == reviewed.id }
    LaunchedEffect(reviewed, reviewedActive) {
        if (!reviewedActive && ruleReview === reviewed) ruleReview = null
    }
    if (reviewed != null && reviewedActive) {
        ActiveCompletionRuleDetails(reviewed, isCurrent = {
            ruleReview === reviewed && LocalCompletionNotices.activityVisible(context) &&
                LocalCompletionNotices.watches.reviewRule(reviewed.id) == reviewed
        }) { ruleReview = null }
    }

    val host = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    var reviewing by remember(policy, foreground) { mutableStateOf<LocalCompletionHistoryStore.Receipt?>(null) }
    var reviewingWebhook by remember(policy, foreground) { mutableStateOf<LocalCompletionHistoryStore.Receipt?>(null) }
    var busy by remember { mutableStateOf(false) }
    val receipts = history
    var filter by remember(policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(CompletionHistoryFilter.ALL) }
    val shown = receipts.orEmpty().filter(filter::accepts)
    SettingsCard {
    Text(tr("common.history", "History"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    if (!reading && !receipts.isNullOrEmpty()) {
        HistoryFilterChoices(filter, !busy && !clearing) { filter = it }
        if (filter == CompletionHistoryFilter.UNCERTAIN && shown.isNotEmpty()) {
            Text(tr("local_completion_automation_options.check_collection_membership_in_details_the_receiving",
                "Check Collection membership in Details, the receiving app or the webhook log before acting again. Use Webhooks to " +
                "compare event IDs. Chunks won’t repeat these actions."))
        }
        if (filter == CompletionHistoryFilter.ERRORS)
            Text(tr("local_completion_automation_options.only_outcomes_specific_to_error_rules_are",
                "Only outcomes specific to error rules are shown. Shared outcomes such as cancellation appear in All activity."))
        Text(tr("local_completion_automation_options.showing_of_results_from_the_last_14",
            "Showing {shownCount} of {receiptsCount} results from the last 14 days",
            shown.size, receipts.size))
    }
    val comparison = if (!reading && !receipts.isNullOrEmpty() && filter == CompletionHistoryFilter.WEBHOOKS)
        androidx.compose.runtime.key(policy, foreground, revision) {
            CompareWebhookLog(receipts, !busy && !clearing)
        } else null
    when {
        reading -> Text(tr("local_completion_automation_options.reading_recent_rule_activity", "Reading recent rule activity…"))
        receipts == null -> Text(tr("local_completion_automation_options.saved_rule_history_is_unavailable",
            "Saved rule history is unavailable."))
        receipts.isEmpty() -> Text(if (interruptions.isEmpty()) tr("local_completion_automation_options.no_recent_rule_activity",
            "No recent rule activity.") else tr("local_completion_automation_options.no_recorded_outcomes",
            "No recorded outcomes."))
        shown.isEmpty() -> Text(tr("local_completion_automation_options.no_activity_matches_this_filter",
            "No activity matches this filter."))
        else -> shown.forEach { receipt ->
            Text("${dates.format(Date(receipt.recordedAt))}. ${receipt.outcome.description}")
            comparison?.note(receipt)?.let { Text(it) }
            WebhookReceiptDetails(receipt, revision, !busy && !clearing)
            if (LocalCompletionNotices.pendingHandoff(receipt)) {
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(enabled = !busy && !clearing, onClick = { reviewing = receipt }, modifier = place) {
                        Text(tr("local_completion_automation_options.review_app_handoff", "Review app handoff"))
                    }
                    OutlinedButton(enabled = !busy && !clearing, onClick = { reviewingWebhook = receipt }, modifier = place) {
                        Text(tr("local_completion_automation_options.review_webhook", "Review webhook"))
                    }
                }
            }
        }
    }
    if (!reading && receipts != null && shown.isNotEmpty()) {
        CopyCompletionHistory(receipts, shown, revision, clearing)
    }
    }
    val offer = reviewing
    if (offer != null && receipts?.contains(offer) == true && LocalCompletionNotices.pendingHandoff(offer)) {
        fun current() = reviewing == offer && !clearing && policy == TransferPrivacyPolicyStore.revision &&
            foreground == TransferPrivacyRuntime.lifecycleRevision && lifecycle.currentState == Lifecycle.State.RESUMED &&
            LocalCompletionNotices.activityVisible(context)
        CompletionHandoffDialog(offer, busy, ::current, close = { if (!busy) reviewing = null }) { target ->
            if (!busy && current()) {
                busy = true
                error = null
                scope.launch {
                    try {
                        error = if (target != null) submitCompletionHandoff(host, offer, target, ::current)
                        else if (withContext(Dispatchers.IO) {
                            LocalCompletionNotices.transitionHandoff(context, offer, LocalCompletionWatches.Outcome.HANDOFF_REVOKED)
                        }) tr("local_completion_automation_options.app_handoff_revoked", "App handoff revoked.") else tr("local_completion_automation_options.could_not_confirm_revocation",
                            "Could not confirm revocation.")
                    } finally {
                        reviewing = null
                        busy = false
                    }
                }
            }
        }
    }
    val webhookOffer = reviewingWebhook
    if (webhookOffer != null && (busy || receipts?.contains(webhookOffer) == true &&
            LocalCompletionNotices.pendingHandoff(webhookOffer))) {
        fun current() = reviewingWebhook == webhookOffer && !clearing && policy == TransferPrivacyPolicyStore.revision &&
            foreground == TransferPrivacyRuntime.lifecycleRevision && lifecycle.currentState == Lifecycle.State.RESUMED &&
            LocalCompletionNotices.activityVisible(context)
        CompletionWebhookDialog(webhookOffer, busy, ::current, close = { if (!busy) reviewingWebhook = null }) {
                webhook, review, secret ->
            if (!busy && current()) {
                busy = true
                error = null
                scope.launch {
                    try {
                        error = if (review != null) submitCompletionWebhook(context, webhookOffer, review, secret,
                            webhook, ::current)
                        else if (withContext(Dispatchers.IO) {
                            LocalCompletionNotices.transitionHandoff(context, webhookOffer,
                                LocalCompletionWatches.Outcome.WEBHOOK_REVOKED)
                        }) tr("common.webhook_offer_revoked", "Webhook offer revoked.") else tr("local_completion_automation_options.could_not_confirm_revocation",
                            "Could not confirm revocation.")
                    } finally {
                        reviewingWebhook = null
                        busy = false
                    }
                }
            }
        }
    }
    error?.let { Text(it) }
    if (!reading && filter == CompletionHistoryFilter.ALL && (receipts == null || receipts.isNotEmpty() || interruptions.isNotEmpty())) OutlinedButton(
        enabled = !clearing && !busy,
        onClick = {
            if (clearing) return@OutlinedButton
            clearing = true
            error = null
            scope.launch {
                try {
                    val cleared = withContext(Dispatchers.IO) { LocalCompletionNotices.clearHistory(context) }
                    if (!cleared) error = tr("local_completion_automation_options.rule_history_could_not_be_cleared",
                        "Rule history could not be cleared.")
                } finally {
                    clearing = false
                }
            }
        },
        modifier = Modifier.heightIn(min = 48.dp)
    ) { Text(tr("local_completion_automation_options.clear_rule_history", "Clear rule history")) }
}

@Composable
private fun ActiveCompletionRuleDetails(
    reviewed: LocalCompletionWatches.ActiveReview,
    isCurrent: () -> Boolean,
    close: () -> Unit
) {
    val report = remember(reviewed) {
        val rule = reviewed.rule
        val conditions = rule.checks(DeviceTransferConditions(null, null, null, null)).map { it.label }
        buildList {
            add(LocalCompletionWatches.Rule.shownName(rule.name))
            add(tr("local_completion_automation_options.scope_this_device_current_download_session",
                "Scope · This device, current download session"))
            add(if (rule.onError) tr("local_completion_automation_options.when_retryable_engine_error", "When · Retryable engine error") else tr("local_completion_automation_options.when_the_selected_files_are_verified_complete",
                "When · The selected files are verified complete"))
            add(tr("local_completion_automation_options.selection_files_bytes",
                "Selection · {selectedFiles} files · {selectedBytes} bytes",
                reviewed.selectedFiles, reviewed.selectedBytes))
            if (conditions.isEmpty()) add(tr("local_completion_automation_options.only_if_no_extra_conditions",
                "Only if · No extra conditions"))
            else {
                add(tr("local_completion_automation_options.only_if", "Only if · {matchLabel}", rule.match.label))
                addAll(conditions)
            }
            add(tr("local_completion_automation_options.then_post_one_android_notification", "Then · Post one Android notification"))
            reviewed.collection?.let { add(tr("local_completion_automation_options.then_add_to_collection_on_this_device",
                "Then · Add to Collection on this device · {name}",
                it.name)) }
            reviewed.webhook?.let {
                add(tr("local_completion_automation_options.then_send_one_webhook_post",
                    "Then · Send one webhook POST · {reviewLabel}",
                    it.review.label))
                add(if (it.review.omitTime) tr("local_completion_automation_options.utc_event_time_omitted", "UTC event time omitted") else tr("local_completion_automation_options.includes_utc_event_time",
                    "Includes UTC event time"))
            }
            if (rule.offerHandoff) add(tr("local_completion_automation_options.then_offer_an_app_or_webhook_delivery",
                "Then · Offer an app or webhook delivery for foreground confirmation"))
        }.joinToString("\n")
    }
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var targets by remember(reviewed, policy, TransferPrivacyRuntime.visibilityRevision) {
        mutableStateOf<List<LocalCompletionWatches.ActiveReview>?>(null)
    }
    val choices = targets
    if (choices != null) {
        CopyCompletionSettings(reviewed, choices, current = {
            targets === choices && policy == TransferPrivacyPolicyStore.revision &&
                foreground == TransferPrivacyRuntime.lifecycleRevision &&
                lifecycle.currentState == Lifecycle.State.RESUMED && isCurrent()
        }, cancel = { targets = null }, done = close)
        return
    }
    var editing by remember(reviewed, policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    if (editing) {
        ReviewableAlertDialog(onDismissRequest = close, title = { Text(tr("local_completion_automation_options.edit_rule",
            "Edit rule {id}",
            reviewed.id)) },
            confirmButton = {},
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(LocalCompletionWatches.Rule.shownName(reviewed.rule.name))
                    Text(tr("local_completion_automation_options.selected_files_bytes",
                        "{selectedFiles} selected files · {selectedBytes} bytes",
                        reviewed.selectedFiles, reviewed.selectedBytes))
                    CompletionTemplateEditor(null, null, emptyList(), true, cancel = { editing = false },
                        test = null, active = reviewed.rule,
                        selection = remember(reviewed) { LocalCompletionNotices.watches.selectionFor(reviewed) },
                        save = { draft ->
                            if (editing && policy == TransferPrivacyPolicyStore.revision &&
                                foreground == TransferPrivacyRuntime.lifecycleRevision &&
                                lifecycle.currentState == Lifecycle.State.RESUMED && isCurrent()) {
                                LocalCompletionNotices.watches.revise(reviewed, draft)
                            }
                            close()
                        })
                }
            })
        return
    }
    val clipboard = rememberInformationClipboard(reviewed, sensitive = true, authorized = isCurrent)
    ReviewableAlertDialog(
        onDismissRequest = close,
        title = { Text(if (reviewed.rule.onError) tr("local_completion_automation_options.active_error_rule", "Active error rule") else tr("local_completion_automation_options.active_completion_rule",
            "Active completion rule")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectableInformation(clipboard) { Text(report) }
                if (reviewed.collection != null || reviewed.webhook != null) {
                    Text(if (reviewed.webhook != null) tr("local_completion_automation_options.keep_the_notification_conditions_and_selected_files",
                        "Keep the notification, conditions and selected files. No webhook will be sent.")
                        else tr("local_completion_automation_options.keep_the_notification_conditions_and_selected_files_2",
                            "Keep the notification, conditions and selected files. Existing Collection membership stays unchanged."))
                    OutlinedButton(onClick = {
                        if (policy == TransferPrivacyPolicyStore.revision &&
                            foreground == TransferPrivacyRuntime.lifecycleRevision &&
                            lifecycle.currentState == Lifecycle.State.RESUMED && isCurrent()) {
                            LocalCompletionNotices.watches.withdrawCollection(reviewed)
                        }
                        close()
                    }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (reviewed.webhook != null) tr("local_completion_automation_options.cancel_webhook_and_keep_notification",
                            "Cancel webhook and keep notification")
                            else tr("local_completion_automation_options.cancel_collection_action_and_keep_notification",
                                "Cancel Collection action and keep notification"))
                    }
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    if (reviewed.collection == null && reviewed.webhook == null) OutlinedButton(onClick = { if (isCurrent()) editing = true }, modifier = place) {
                        Text(if (reviewed.rule.onError) tr("local_completion_automation_options.edit_error_conditions",
                            "Edit error conditions") else tr("local_completion_automation_options.edit_conditions_and_delivery_preference",
                            "Edit conditions and delivery preference"))
                    }
                    if (reviewed.collection == null && reviewed.webhook == null) OutlinedButton(onClick = {
                        if (isCurrent()) targets = LocalCompletionNotices.watches.copyTargets(reviewed)
                    }, modifier = place) { Text(tr("local_completion_automation_options.apply_settings_to_other_active_rules",
                        "Apply settings to other active rules…")) }
                }
                if (reviewed.collection == null && reviewed.webhook == null) Text(tr("local_completion_automation_options.reuse_the_event_conditions_and_delivery_preference",
                    "Reuse the event, conditions and delivery preference. The name stays private. You can save a device-only " +
                    "fingerprint to match these files later."))
                if (reviewed.collection == null && reviewed.webhook == null) LocalCompletionTemplatePicker(
                    draft = reviewed.rule.copy(name = LocalCompletionWatches.Rule.SUGGESTED_NAME),
                    selection = remember(reviewed) { LocalCompletionNotices.watches.selectionFor(reviewed) })
            }
        },
        confirmButton = { OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("local_completion_automation_options.copy_active_rule", "Copy active rule"))
        } },
        dismissButton = { OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.done", "Done")) } }
    )
}

@Composable
private fun CopyCompletionHistory(
    all: List<LocalCompletionHistoryStore.Receipt>,
    receipts: List<LocalCompletionHistoryStore.Receipt>,
    revision: Long,
    clearing: Boolean
) {
    val context = LocalContext.current.applicationContext
    var open by remember(revision, receipts) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = !clearing,
        modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("local_completion_automation_options.review_rule_history_copy", "Review rule history copy"))
    }
    if (open) {
        val report = remember(receipts) {
            receipts.joinToString("\n") { "${Instant.ofEpochMilli(it.recordedAt)} · ${it.outcome.description}" }
        }
        val clipboard = rememberInformationClipboard(receipts, sensitive = true) {
            open && !clearing && LocalCompletionNotices.historyRevision.value == revision &&
                LocalCompletionNotices.readHistory(context) == all
        }
        ReviewableAlertDialog(
            onDismissRequest = { open = false },
            title = { Text(tr("local_completion_automation_options.anonymous_rule_history", "Anonymous rule history")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectableInformation(clipboard) { Text(report) }
                }
            },
            confirmButton = { TextButton(onClick = { clipboard.copy(report) }) { Text(tr("local_completion_automation_options.copy_rule_history",
                "Copy rule history")) } },
            dismissButton = { TextButton(onClick = { open = false }) { Text(tr("common.done", "Done")) } }
        )
    }
}

@Composable
private fun CompletionHandoffDialog(
    receipt: LocalCompletionHistoryStore.Receipt, busy: Boolean, current: () -> Boolean,
    close: () -> Unit, decide: (CompletionRecipient?) -> Unit
) {
    val context = LocalContext.current.applicationContext
    var recipients by remember(receipt) { mutableStateOf<List<CompletionRecipient>?>(null) }
    var selected by remember(receipt) { mutableStateOf<CompletionRecipient?>(null) }
    val summary = completionSummary(receipt)
    LaunchedEffect(receipt) {
        recipients = withContext(Dispatchers.IO) { completionRecipients(context) }
    }
    val clipboard = rememberInformationClipboard(receipt, sensitive = true) {
        !busy && current() && LocalCompletionNotices.pendingHandoff(receipt) &&
            LocalCompletionNotices.readHistory(context)?.contains(receipt) == true
    }
    val target = selected
    val choices = recipients
    ReviewableAlertDialog(
        onDismissRequest = close,
        title = { Text(tr("local_completion_automation_options.review_app_handoff", "Review app handoff")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("local_completion_automation_options.only_this_text_will_be_shared_the",
                    "Only this text will be shared. The receiving app may store or forward it."))
                Text(summary)
                when {
                    choices == null -> Text(tr("local_completion_automation_options.checking_available_apps", "Checking available apps…"))
                    choices.isEmpty() -> Text(tr("local_completion_automation_options.no_compatible_app_available",
                        "No compatible app available."))
                    target == null -> {
                        Text(tr("local_completion_automation_options.choose_one_app_by_package_and_activity",
                            "Choose one app by package and activity"))
                        choices.forEach { app ->
                            OutlinedButton(onClick = { selected = app }, enabled = !busy) {
                                Text(app.component.flattenToShortString())
                            }
                        }
                    }
                    else -> {
                        Text(tr("local_completion_automation_options.send_to",
                            "Send to {flattenToShortString}",
                            target.component.flattenToShortString()))
                        TextButton(onClick = { selected = null }, enabled = !busy) { Text(tr("local_completion_automation_options.change_app",
                            "Change app")) }
                    }
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    TextButton(onClick = { clipboard.copy(summary) }, enabled = !busy, modifier = place) { Text(tr("common.copy_summary",
                        "Copy summary")) }
                    TextButton(onClick = { decide(null) }, enabled = !busy, modifier = place) { Text(tr("local_completion_automation_options.revoke_handoff",
                        "Revoke handoff")) }
                }
            }
        },
        confirmButton = {
            if (target != null) TextButton(onClick = { decide(target) }, enabled = !busy) { Text(tr("local_completion_automation_options.send_once",
                "Send once")) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text(tr("common.close", "Close")) } }
    )
}

@Composable
private fun DurableNoticeList(context: android.content.Context) {
    val revision by DurableDownloadNotices.revision.collectAsState()
    val scope = rememberCoroutineScope()
    val reviewedRevision = revision
    var entries by remember(reviewedRevision) { mutableStateOf(emptyList<DurableDownloadNotices.Entry>()) }
    var issue by remember { mutableStateOf(false) }
    LaunchedEffect(revision) {
        val loaded = withContext(Dispatchers.IO) { DurableDownloadNotices.read(context) }
        issue = loaded == null
        entries = loaded.orEmpty()
    }
    Text(tr("local_completion_automation_options.notices_across_restarts_waiting",
        "Notices across restarts · {entriesCount} waiting",
        entries.count { it.state == DurableDownloadNotices.State.WAITING }))
    Text(tr("local_completion_automation_options.in_a_running_download_find_a_rule",
        "In a running download, find a rule saved for that file selection and enable a notice. The service checks current conditions " +
        "when it sees the event. A notification already submitted cannot be recalled here."))
    if (issue) Text(tr("local_completion_automation_options.could_not_confirm_saved_notices_reopen_automation",
        "Could not confirm saved notices. Reopen Automation to check."))
    entries.forEach { entry ->
        val waiting = entry.state == DurableDownloadNotices.State.WAITING
        val id = entry.id.toString().take(8)
        Text(entry.displayName)
        Text("$id · ${entry.state.label} · ${DateFormat.getDateTimeInstance().format(Date(entry.at))}\n" +
            entry.rule.templateDescription(entry.fileCount))
        entry.trigger?.let { trigger ->
            var expanded by remember(entry) { mutableStateOf(false) }
            OutlinedButton({ expanded = !expanded }, Modifier.heightIn(min = 48.dp)) {
                Text(if (expanded) tr("local_completion_automation_options.hide_observation", "Hide observation") else tr("local_completion_automation_options.review_observation",
                    "Review observation {id}",
                    id))
            }
            if (expanded) {
                val summary = tr("local_completion_automation_options.notice",
                    "{summary}\nNotice · {stateLabel}",
                    trigger.summary(), entry.state.label)
                val clipboard = rememberInformationClipboard(entry, sensitive = true) {
                    expanded && reviewedRevision == DurableDownloadNotices.revision.value &&
                        LocalCompletionNotices.activityVisible(context)
                }
                SelectableInformation(clipboard) { Text(summary) }
                TextButton({ clipboard.copy(summary) }) { Text(tr("local_completion_automation_options.copy_observation",
                    "Copy observation")) }
            }
        }
        entry.uploadSummary()?.let { Text(it) }
        entry.collection?.let { Text(tr("local_completion_automation_options.also_requires_exact_local_collection",
            "Also requires exact Local Collection · {value}",
            it)) }
        if (entry.rule.offerHandoff && entry.state == DurableDownloadNotices.State.POSTED) {
            Text(tr("local_completion_automation_options.check_history_for_a_delivery_review_it",
                "Check History for a delivery review. It expires on restart or when history is cleared. Clearing this result leaves " +
                "History unchanged."))
        }
        if (waiting || entry.state == DurableDownloadNotices.State.PAUSED) {
            EditDurableNotice(context, entry, id) { issue = it }
        }
        if (waiting) OutlinedButton({
            scope.launch {
                issue = !withContext(Dispatchers.IO) {
                    LocalCompletionNotices.activityVisible(context) && DurableDownloadNotices.pause(context, entry)
                }
            }
        }, Modifier.heightIn(min = 48.dp)) { Text(tr("local_completion_automation_options.pause_notice", "Pause notice {id}", id)) }
        if (entry.state == DurableDownloadNotices.State.PAUSED) {
            Text(tr("local_completion_automation_options.to_resume_open_this_running_download_and",
                "To resume, open this running download and find saved rules for the same selected files. Missed events stay skipped."))
        }
        OutlinedButton({
            scope.launch {
                issue = !withContext(Dispatchers.IO) {
                    LocalCompletionNotices.activityVisible(context) && DurableDownloadNotices.remove(context, entry)
                }
            }
        }, Modifier.heightIn(min = 48.dp)) {
            Text(if (waiting || entry.state == DurableDownloadNotices.State.PAUSED) tr("local_completion_automation_options.cancel_notice",
                "Cancel notice {id}",
                id) else tr("local_completion_automation_options.clear_result",
                "Clear result {id}",
                id))
        }
    }
}

@Composable
private fun EditDurableNotice(context: android.content.Context, entry: DurableDownloadNotices.Entry,
                              id: String, reportIssue: (Boolean) -> Unit) {
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var open by remember(entry, policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.heightIn(min = 48.dp)) { Text(tr("local_completion_automation_options.edit_notice",
        "Edit notice {id}",
        id)) }
    if (!open) return
    val scope = rememberCoroutineScope()
    var busy by remember(entry) { mutableStateOf(false) }
    fun current() = open && policy == TransferPrivacyPolicyStore.revision &&
        foreground == TransferPrivacyRuntime.lifecycleRevision && lifecycle.currentState == Lifecycle.State.RESUMED
    ReviewableAlertDialog(onDismissRequest = { if (!busy) open = false }, confirmButton = {},
        title = { Text(tr("local_completion_automation_options.notice_2", "Notice {id} · {stateLabel}", id, entry.state.label)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                var name by remember(entry) { mutableStateOf(entry.displayName) }
                NoticeNameField(name, !busy) { name = it }
                CompletionTemplateEditor(null, null, emptyList(), !busy && DurableDownloadNotices.validLabel(name),
                    renamed = name != entry.displayName, cancel = { open = false },
                    test = null, active = entry.rule, durable = true, fileCount = entry.fileCount, save = { draft ->
                        if (!busy && current()) {
                            busy = true
                            scope.launch {
                                val changed = withContext(Dispatchers.IO) {
                                    DurableDownloadNotices.revise(context, entry, draft, name) {
                                        LocalCompletionNotices.activityVisible(context) && current()
                                    }
                                }
                                if (current()) reportIssue(!changed)
                                open = false
                            }
                        }
                    })
            }
        })
}
