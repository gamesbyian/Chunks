package io.github.gamesbyian.chunks

import android.app.NotificationManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun LocalCompletionNoticePanel(
    shown: LocalTransferStatus,
    current: Boolean,
    readDeviceConditions: (Context) -> DeviceTransferConditions = { DeviceTransferConditions.read(it) },
    readSelection: () -> LocalCompletionObservation?
) {
    val context = LocalContext.current.applicationContext
    val key = LocalCompletionWatches.key(shown)
    val outcomes by LocalCompletionNotices.watches.outcomes.collectAsState()
    val canWatch = current && LocalCompletionWatches.canWatch(shown)
    val latestWatchable by rememberUpdatedState(canWatch)
    val privacyRevision = TransferPrivacyPolicyStore.revision
    val view = remember(key, canWatch, privacyRevision) { Any() }
    val latestView by rememberUpdatedState(view)
    val scope = rememberCoroutineScope()
    var pending by remember(view) { mutableStateOf(false) }
    var review by remember(view) { mutableStateOf<CompletionReview?>(null) }
    // A destination belongs to one open preview. Any reset or new preview needs a fresh check.
    var webhookMode by remember(view, review) { mutableStateOf(false) }
    var webhookAction by remember(view, review) { mutableStateOf<LocalCompletionWatches.WebhookAction?>(null) }
    var name by remember(view) { mutableStateOf(LocalCompletionWatches.Rule.SUGGESTED_NAME) }
    var requireCharging by remember(view) { mutableStateOf(false) }
    var requireUnmetered by remember(view) { mutableStateOf(false) }
    var collection by remember(view) { mutableStateOf("") }
    var onError by remember(view) { mutableStateOf(false) }
    var offerHandoff by remember(view) { mutableStateOf(false) }
    var requireWifi by remember(view) { mutableStateOf(false) }
    var batteryText by remember(view) { mutableStateOf("") }
    val battery = batteryText.toIntOrNull()?.takeIf { it in 1..100 }
    var sizeText by remember(view) { mutableStateOf("") }
    var hoursText by remember(view) { mutableStateOf("") }
    val hours = CompletionHours.parse(hoursText)
    var upperText by remember(view) { mutableStateOf("") }
    val upper = upperText.minimumSelectionMiB()
    val size = sizeText.minimumSelectionMiB()
    val valid = (hoursText.isEmpty() || hours != null) && validSelectionRange(sizeText, upperText) && (batteryText.isEmpty() || battery != null)
    var match by remember(view) { mutableStateOf(LocalCompletionWatches.Rule.Match.ALL) }
    val selected = hours != null || requireCharging || requireUnmetered || requireWifi || battery != null || size != null || upper != null
    val effectiveMatch = if (selected) match else LocalCompletionWatches.Rule.Match.ALL
    var checkedConditions by remember(view, review, requireCharging, requireUnmetered, requireWifi, batteryText, sizeText, upperText, hoursText, effectiveMatch) {
        mutableStateOf<List<String>?>(null)
    }
    var blocked by remember(view) { mutableStateOf(false) }
    var notice by remember(view) { mutableStateOf<String?>(null) }
    val outcome = outcomes[key]
    fun usePreset(preset: LocalCompletionWatches.Rule) {
        requireCharging = preset.requireCharging
        requireUnmetered = preset.requireUnmetered
        requireWifi = preset.requireWifi
        hoursText = preset.hours?.toString().orEmpty()
        upperText = preset.maximumSelectedMiB?.toString().orEmpty()
        sizeText = preset.minimumSelectedMiB?.toString().orEmpty()
        batteryText = preset.minimumBatteryPercent?.toString().orEmpty()
        match = preset.match
        offerHandoff = preset.offerHandoff
        checkedConditions = null
    }
    val finished = current && shown.nativeReviewToken.isNotBlank() && LocalCompletionWatches.completed(shown)
    if (outcome == null && !canWatch) {
        if (finished) androidx.compose.runtime.key(view, TransferPrivacyRuntime.lifecycleRevision) {
            SavedSelectionRecovery(key, true, true, readSelection) { _, _ -> }
        }
        return
    }

    if (outcome == LocalCompletionWatches.Outcome.WATCHING) {
        Text(tr("local_completion_notice_panel.watching_this_download_while_its_current_engine",
            "Watching this download while its current engine session runs."),
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            LocalCompletionNotices.watches.cancel(key)
            scope.launch(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
        },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_completion_notice_panel.cancel_download_notice",
                "Cancel download notice")) }
    } else {
        outcome?.let { Text(it.description, style = MaterialTheme.typography.bodySmall) }
        if (canWatch) {
            fun checkSelection(
                enable: CompletionReview?, rule: LocalCompletionWatches.Rule? = null, checkOnly: Boolean = false,
                placement: LocalCompletionWatches.CollectionAction? = null,
                webhook: LocalCompletionWatches.WebhookAction? = null
            ) {
                if (pending) return
                pending = true
                blocked = false
                notice = null
                checkedConditions = null
                scope.launch {
                    try {
                        val (allowed, selection, checks) = withContext(Dispatchers.IO) {
                            val authorized = LocalCompletionNotices.allowed(context, rule?.onError)
                            val selection = if (authorized) readSelection() else null
                            val checks = if (checkOnly && selection != null && rule != null &&
                                LocalCompletionWatches.key(selection.status) == key && CompletionReview.from(selection) == enable)
                                rule.checks(readDeviceConditions(context), selection.status.wantedBytes) else emptyList()
                            Triple(authorized, selection, checks)
                        }
                        notice = when {
                            !allowed || TransferPrivacyPolicyStore.revision != privacyRevision ||
                                !LocalCompletionNotices.allowed(context, rule?.onError) -> {
                                review = null
                                blocked = LocalCompletionNotices.activityVisible(context)
                                tr("local_completion_notice_panel.completion_notices_need_android_notifications_and_visibl",
                                    "Completion notices need Android notifications and visible transfer activity.")
                            }
                            !latestWatchable || latestView !== view || selection == null ||
                                LocalCompletionWatches.key(selection.status) != key ||
                                !LocalCompletionWatches.canWatch(selection.status) -> {
                                review = null
                                tr("local_completion_notice_panel.the_download_changed_refresh_before_watching",
                                    "The download changed. Refresh before watching.")
                            }
                            enable == null -> {
                                review = CompletionReview.from(selection)
                                tr("local_completion_notice_panel.preview_only_no_notice_was_scheduled",
                                    "Preview only. No notice was scheduled.")
                            }
                            enable != review || CompletionReview.from(selection) != enable -> {
                                review = null
                                tr("local_completion_notice_panel.the_selected_files_changed_review_the_download",
                                    "The selected files changed. Review the download again.")
                            }
                            checkOnly -> {
                                checkedConditions = listOf(
                                    tr("local_completion_notice_panel.current_check_reviewed_files_still_selected",
                                        "Current check · {selectedFilesCount} reviewed files still selected",
                                        selection.selectedFiles.size)
                                ) + requireNotNull(rule).conditionReport(checks)
                                null
                            }
                            rule != null && LocalCompletionNotices.watches.watch(
                                selection.status, selection.selectedFiles, rule, placement, webhook) -> {
                                collection = ""
                                webhookMode = false
                                webhookAction = null
                                review = null
                                withContext(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
                                null
                            }
                            else -> tr("local_completion_notice_panel.could_not_watch_this_download", "Could not watch this download.")
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        review = null
                        notice = tr("local_completion_notice_panel.could_not_verify_the_current_download",
                            "Could not verify the current download.")
                    } finally {
                        pending = false
                    }
                }
            }

            val openReview = review
            if (openReview == null) {
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(enabled = !pending, modifier = place,
                        onClick = {
                            onError = false
                            if (name == tr("local_completion_notice_panel.download_error", "Download error")) name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                            checkSelection(null)
                        }) { Text(tr("local_completion_notice_panel.notify_when_selected_files_finish", "Notify when selected files finish")) }
                    OutlinedButton(enabled = !pending, modifier = place,
                        onClick = {
                            collection = ""
                            onError = true
                            name = tr("local_completion_notice_panel.download_error", "Download error")
                            offerHandoff = false
                            webhookMode = false
                            webhookAction = null
                            checkSelection(null)
                        }) { Text(tr("local_completion_notice_panel.notify_on_download_error", "Notify on download error")) }
                }
                androidx.compose.runtime.key(view, TransferPrivacyRuntime.lifecycleRevision) {
                    SavedSelectionRecovery(key, false, !pending, readSelection) { preset, observation ->
                        collection = ""
                        onError = preset.onError
                        name = if (onError) tr("local_completion_notice_panel.download_error", "Download error") else LocalCompletionWatches.Rule.SUGGESTED_NAME
                        usePreset(preset)
                        notice = tr("local_completion_notice_panel.saved_settings_restored_for_review_no_rule",
                            "Saved settings restored for review. No rule is active yet.")
                        review = CompletionReview.from(observation)
                    }
                }
            } else {
                OutlinedTextField(value = name, onValueChange = {
                    if (it.length <= LocalCompletionWatches.Rule.MAX_NAME_LENGTH) name = it
                }, enabled = !pending, singleLine = true, label = { Text(tr("common.rule_name", "Rule name")) })
                Text(if (onError) tr("local_completion_notice_panel.when_this_download_reports_a_retryable_engine",
                    "When this download reports a retryable engine error. No retry or external delivery.")
                    else tr("local_completion_notice_panel.when_the_selected_files_are_verified_complete",
                        "When the selected files are verified complete on this device"))
                Text(tr("local_completion_notice_panel.only_if_the_same_selected_files_are",
                    "Only if the same {selectedFilesCount} selected files are still wanted",
                    openReview.selectedFiles.size))
                val all = effectiveMatch == LocalCompletionWatches.Rule.Match.ALL
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = requireCharging, onClick = { requireCharging = !requireCharging },
                        enabled = !pending, label = { Text(if (all) tr("common.only_while_charging", "Only while charging") else tr("common.charging", "Charging")) },
                        modifier = Modifier.heightIn(min = 48.dp))
                    FilterChip(selected = requireUnmetered, onClick = { requireUnmetered = !requireUnmetered },
                        enabled = !pending, label = { Text(if (all) tr("local_completion_notice_panel.only_on_an_unmetered_connection",
                            "Only on an unmetered connection") else tr("common.unmetered_connection",
                            "Unmetered connection")) },
                        modifier = Modifier.heightIn(min = 48.dp))
                    FilterChip(selected = requireWifi, onClick = { requireWifi = !requireWifi },
                        enabled = !pending, label = { Text(if (all) tr("local_completion_notice_panel.only_on_wi_fi", "Only on Wi-Fi") else tr("common.wi_fi", "Wi-Fi")) },
                        modifier = Modifier.heightIn(min = 48.dp))
                }
                OutlinedTextField(value = batteryText, onValueChange = {
                    if (it.length <= 3 && it.all { digit -> digit in '0'..'9' }) batteryText = it
                }, enabled = !pending, singleLine = true, isError = batteryText.isNotEmpty() && battery == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(tr("common.minimum_battery_percent", "Minimum battery percent")) },
                    supportingText = { Text(if (batteryText.isEmpty() || battery != null) tr("common.leave_blank_for_any_battery_level",
                        "Leave blank for any battery level.") else tr("local_completion_notice_panel.enter_1_to_100",
                        "Enter 1 to 100.")) })
                CompletionHoursField(hoursText, !pending) { hoursText = it }
                SelectionSizeFields(sizeText, upperText, !pending, { sizeText = it }, { upperText = it })
                if (selected) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalCompletionWatches.Rule.Match.entries.forEach { choice ->
                            FilterChip(selected = effectiveMatch == choice, onClick = { match = choice },
                                enabled = !pending, label = { Text(choice.label) },
                                modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                    val timing = if (onError) tr("local_completion_notice_panel.when_the_error_occurs", "when the error occurs.") else tr("local_completion_notice_panel.when_the_files_finish",
                        "when the files finish.")
                    Text(when (effectiveMatch) {
                        LocalCompletionWatches.Rule.Match.ALL -> tr("local_completion_notice_panel.android_must_confirm_every_selected_condition",
                            "Android must confirm every selected condition {timing}",
                            timing)
                        LocalCompletionWatches.Rule.Match.ANY -> tr("local_completion_notice_panel.android_must_confirm_at_least_one_selected",
                            "Android must confirm at least one selected condition {timing}",
                            timing)
                        LocalCompletionWatches.Rule.Match.NONE -> tr("local_completion_notice_panel.android_must_report_every_selected_condition_as",
                            "Android must report every selected condition as unmet {timing}",
                            timing)
                    })
                }
                Text(tr("local_completion_notice_panel.then_post_one_android_notification_during_this",
                    "Then post one Android notification during this download session"))
                val collectionName = collection.takeIf { it.length <= 256 }?.let(CollectionMembershipRules::cleanName)
                val validCollection = collection.isEmpty() || collectionName != null
                if (!onError && !offerHandoff && !webhookMode) {
                    OutlinedTextField(collection, { collection = it.take(257) },
                        enabled = !pending, isError = !validCollection, singleLine = true,
                        label = { Text(tr("local_completion_notice_panel.also_add_to_collection_optional",
                            "Also add to Collection (optional)")) })
                    if (collection.isNotEmpty()) Text(if (collectionName == null) tr("local_completion_notice_panel.enter_a_valid_collection_name",
                        "Enter a valid Collection name.")
                        else tr("local_completion_notice_panel.after_the_notice_add_this_download_to",
                            "After the notice, add this download to “{collectionName}” on this device. No files move. Remove it later " +
                            "in Details.",
                            collectionName))
                }
                if (!onError && collection.isEmpty() && !webhookMode) FilterChip(selected = offerHandoff, onClick = { offerHandoff = !offerHandoff },
                    enabled = !pending, label = { Text(tr("common.offer_delivery_review", "Offer delivery review")) })
                if (!onError && collection.isEmpty() && !offerHandoff) FilterChip(selected = webhookMode,
                    onClick = { webhookMode = !webhookMode; webhookAction = null },
                    enabled = !pending, label = { Text(tr("local_completion_notice_panel.send_webhook_after_the_notice",
                        "Send webhook after the notice")) })
                if (webhookMode) androidx.compose.runtime.key(view, openReview) {
                    CompletionRuleWebhookFields(!pending, privacyRevision) { webhookAction = it }
                }
                if (offerHandoff) Text(tr("local_completion_notice_panel.after_the_notice_review_the_event_and",
                    "After the notice, review the event and time in Automation history. Choose an app or an HTTPS webhook and confirm " +
                    "one send. Offers expire when Chunks restarts or history is cleared."))
                val label = name.trim()
                fun ruleWithName(ruleName: String) = LocalCompletionWatches.Rule(
                    ruleName, requireCharging, requireUnmetered, requireWifi, effectiveMatch, battery, offerHandoff, onError, size, upper, hours)
                if (collection.isEmpty() && !webhookMode) androidx.compose.runtime.key(view, openReview, onError) {
                    LocalCompletionTemplatePicker(!pending,
                        if (valid) ruleWithName(LocalCompletionWatches.Rule.SUGGESTED_NAME) else null,
                        onError = onError,
                        selection = remember(key, openReview) {
                            LocalCompletionTemplates.Selection(key, openReview.wantedBytes, openReview.selectedFiles)
                        }
                    ) { preset ->
                        usePreset(preset)
                        notice = tr("local_completion_notice_panel.template_applied_to_this_preview_no_notice",
                            "Template applied to this preview. No notice was scheduled.")
                    }
                }
                OutlinedButton(enabled = !pending && valid, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    checkSelection(openReview, ruleWithName(LocalCompletionWatches.Rule.SUGGESTED_NAME), checkOnly = true)
                }) { Text(tr("local_completion_notice_panel.check_current_rule_conditions", "Check current rule conditions")) }
                checkedConditions?.let { lines ->
                    val clipboard = rememberInformationClipboard(lines, sensitive = true) {
                        latestWatchable && latestView === view && checkedConditions === lines &&
                            TransferPrivacyPolicyStore.revision == privacyRevision
                    }
                    SelectableInformation(clipboard) { Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall) }
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(enabled = !pending && valid && validCollection && LocalCompletionWatches.Rule.validName(label) &&
                        (!webhookMode || webhookAction != null),
                        modifier = place,
                        onClick = {
                            checkSelection(openReview, ruleWithName(label), placement = collectionName?.let {
                                LocalCompletionWatches.CollectionAction(it, privacyRevision)
                            }, webhook = webhookAction.takeIf { webhookMode })
                        }) {
                        Text(if (onError) tr("local_completion_notice_panel.enable_error_rule", "Enable error rule") else tr("local_completion_notice_panel.enable_completion_rule",
                            "Enable completion rule"))
                    }
                    OutlinedButton(enabled = !pending, modifier = place,
                        onClick = {
                            review = null
                            collection = ""
                            offerHandoff = false
                            webhookMode = false
                            webhookAction = null
                            name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                            requireCharging = false
                            requireUnmetered = false
                            requireWifi = false
                            sizeText = ""
                            hoursText = ""
                            upperText = ""
                            batteryText = ""
                            match = LocalCompletionWatches.Rule.Match.ALL
                            notice = null
                        }) { Text(tr("local_completion_notice_panel.close_rule_preview", "Close rule preview")) }
                }
            }
        }
    }
    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (blocked && canWatch && outcome != LocalCompletionWatches.Outcome.WATCHING) {
        val host = LocalContext.current
        OutlinedButton(modifier = Modifier.heightIn(min = 48.dp), onClick = {
            val channel = runCatching {
                val manager = host.getSystemService(NotificationManager::class.java)
                AppNoticeChannel.localEvent(onError).takeIf { manager.areNotificationsEnabled() && !AppNoticeChannel.canPostLocalEvent(manager, it) }?.id
            }.getOrNull()
            notice = openNotificationSettings(host, channel) ?: tr("local_completion_notice_panel.review_this_download_again_after_checking_android",
                "Review this download again after checking Android settings.")
        }) { Text(tr("local_completion_notice_panel.open_completion_notification_settings", "Open completion notification settings")) }
    }
}

internal val LocalCompletionWatches.Outcome.description get() = when (this) {
    LocalCompletionWatches.Outcome.COLLECTION_UNCONFIRMED -> tr("local_completion_notice_panel.notice_submitted_collection_membership_unconfirmed_check",
        "Notice submitted. Collection membership unconfirmed. Check Details before making changes.")
    LocalCompletionWatches.Outcome.COLLECTION_CONFIRMED -> tr("local_completion_notice_panel.notice_submitted_collection_membership_verified",
        "Notice submitted. Collection membership verified.")
    LocalCompletionWatches.Outcome.COLLECTION_SKIPPED -> tr("local_completion_notice_panel.notice_submitted_collection_change_skipped",
        "Notice submitted. Collection change skipped.")
    LocalCompletionWatches.Outcome.FAILURE_UNVERIFIED -> tr("local_completion_notice_panel.the_engine_error_could_not_be_confirmed",
        "The engine error could not be confirmed.")
    LocalCompletionWatches.Outcome.FAILURE_DELIVERED -> tr("local_completion_notice_panel.download_error_notice_submitted_to_android",
        "Download error notice submitted to Android.")
    LocalCompletionWatches.Outcome.FAILURE_DELIVERY_BLOCKED -> tr("local_completion_notice_panel.the_download_error_notice_could_not_be",
        "The download error notice could not be posted.")
    LocalCompletionWatches.Outcome.FAILURE_CONDITION_UNMET -> tr("local_completion_notice_panel.engine_error_confirmed_device_conditions_were_unmet",
        "Engine error confirmed. Device conditions were unmet or unavailable.")
    LocalCompletionWatches.Outcome.FINISHED_WITHOUT_FAILURE -> tr("local_completion_notice_panel.the_download_finished_without_a_watched_error",
        "The download finished without a watched error.")
    LocalCompletionWatches.Outcome.WATCHING -> tr("local_completion_notice_panel.waiting_for_the_selected_files_to_finish",
        "Waiting for the selected files to finish.")
    LocalCompletionWatches.Outcome.HANDOFF_REVOKED -> tr("local_completion_notice_panel.notice_submitted_app_handoff_revoked",
        "Notice submitted. App handoff revoked.")
    LocalCompletionWatches.Outcome.HANDOFF_UNCERTAIN -> tr("local_completion_notice_panel.notice_submitted_app_handoff_uncertain_no_retry",
        "Notice submitted. App handoff uncertain. No retry.")
    LocalCompletionWatches.Outcome.HANDOFF_SUBMITTED -> tr("local_completion_notice_panel.notice_and_app_handoff_submitted_to_android",
        "Notice and app handoff submitted to Android. Receipt by the app is unconfirmed.")
    LocalCompletionWatches.Outcome.HANDOFF_BLOCKED -> tr("local_completion_notice_panel.notice_submitted_app_handoff_was_blocked_before",
        "Notice submitted. App handoff was blocked before submission.")
    LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN -> tr("local_completion_notice_panel.webhook_delivery_uncertain_no_retry",
        "Webhook delivery uncertain. No retry.")
    LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED -> tr("local_completion_notice_panel.webhook_acknowledged_over_https_receiver_action_is",
        "Webhook acknowledged over HTTPS. Receiver action is unverified.")
    LocalCompletionWatches.Outcome.WEBHOOK_UNACKNOWLEDGED -> tr("local_completion_notice_panel.webhook_returned_without_acknowledging_delivery_no_retry",
        "Webhook returned without acknowledging delivery. No retry.")
    LocalCompletionWatches.Outcome.WEBHOOK_BLOCKED -> tr("local_completion_notice_panel.webhook_stopped_before_submission",
        "Webhook stopped before submission.")
    LocalCompletionWatches.Outcome.WEBHOOK_REVOKED -> tr("common.webhook_offer_revoked", "Webhook offer revoked.")
    LocalCompletionWatches.Outcome.DELIVERED -> tr("local_completion_notice_panel.completion_notice_submitted_to_android",
        "Completion notice submitted to Android.")
    LocalCompletionWatches.Outcome.DELIVERY_BLOCKED -> tr("local_completion_notice_panel.download_finished_the_completion_notice_could_not",
        "Download finished. The completion notice could not be posted.")
    LocalCompletionWatches.Outcome.CONDITION_UNMET -> tr("local_completion_notice_panel.download_finished_the_selected_device_condition_group",
        "Download finished. The selected device condition group was unmet or unavailable.")
    LocalCompletionWatches.Outcome.FILES_CHANGED -> tr("local_completion_notice_panel.the_selected_files_changed_review_the_download_2",
        "The selected files changed. Review the download before watching again.")
    LocalCompletionWatches.Outcome.FILES_UNVERIFIED -> tr("local_completion_notice_panel.the_current_file_selection_could_not_be",
        "The current file selection could not be verified.")
    LocalCompletionWatches.Outcome.STOPPED -> tr("local_completion_notice_panel.the_download_stopped_before_completing",
        "The download stopped before completing.")
    LocalCompletionWatches.Outcome.TARGET_LOST -> tr("local_completion_notice_panel.the_watched_download_is_no_longer_in",
        "The watched download is no longer in this engine session.")
    LocalCompletionWatches.Outcome.CANCELLED -> tr("local_completion_notice_panel.the_download_rule_was_turned_off",
        "The download rule was turned off.")
}
