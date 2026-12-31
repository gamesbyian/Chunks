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
        Text("Watching this download while its current engine session runs.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            LocalCompletionNotices.watches.cancel(key)
            scope.launch(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
        },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel download notice") }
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
                                "Completion notices need Android notifications and visible transfer activity."
                            }
                            !latestWatchable || latestView !== view || selection == null ||
                                LocalCompletionWatches.key(selection.status) != key ||
                                !LocalCompletionWatches.canWatch(selection.status) -> {
                                review = null
                                "The download changed. Refresh before watching."
                            }
                            enable == null -> {
                                review = CompletionReview.from(selection)
                                "Preview only. No notice was scheduled."
                            }
                            enable != review || CompletionReview.from(selection) != enable -> {
                                review = null
                                "The selected files changed. Review the download again."
                            }
                            checkOnly -> {
                                checkedConditions = listOf(
                                    "Current check · ${selection.selectedFiles.size} reviewed files still selected"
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
                            else -> "Could not watch this download."
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        review = null
                        notice = "Could not verify the current download."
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
                            if (name == "Download error") name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                            checkSelection(null)
                        }) { Text("Notify when selected files finish") }
                    OutlinedButton(enabled = !pending, modifier = place,
                        onClick = {
                            collection = ""
                            onError = true
                            name = "Download error"
                            offerHandoff = false
                            webhookMode = false
                            webhookAction = null
                            checkSelection(null)
                        }) { Text("Notify on download error") }
                }
                androidx.compose.runtime.key(view, TransferPrivacyRuntime.lifecycleRevision) {
                    SavedSelectionRecovery(key, false, !pending, readSelection) { preset, observation ->
                        collection = ""
                        onError = preset.onError
                        name = if (onError) "Download error" else LocalCompletionWatches.Rule.SUGGESTED_NAME
                        usePreset(preset)
                        notice = "Saved settings restored for review. No rule is active yet."
                        review = CompletionReview.from(observation)
                    }
                }
            } else {
                OutlinedTextField(value = name, onValueChange = {
                    if (it.length <= LocalCompletionWatches.Rule.MAX_NAME_LENGTH) name = it
                }, enabled = !pending, singleLine = true, label = { Text("Rule name") })
                Text(if (onError) "When this download reports a retryable engine error. No retry or external delivery."
                    else "When the selected files are verified complete on this device")
                Text("Only if the same ${openReview.selectedFiles.size} selected files are still wanted")
                val all = effectiveMatch == LocalCompletionWatches.Rule.Match.ALL
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = requireCharging, onClick = { requireCharging = !requireCharging },
                        enabled = !pending, label = { Text(if (all) "Only while charging" else "Charging") },
                        modifier = Modifier.heightIn(min = 48.dp))
                    FilterChip(selected = requireUnmetered, onClick = { requireUnmetered = !requireUnmetered },
                        enabled = !pending, label = { Text(if (all) "Only on an unmetered connection" else "Unmetered connection") },
                        modifier = Modifier.heightIn(min = 48.dp))
                    FilterChip(selected = requireWifi, onClick = { requireWifi = !requireWifi },
                        enabled = !pending, label = { Text(if (all) "Only on Wi-Fi" else "Wi-Fi") },
                        modifier = Modifier.heightIn(min = 48.dp))
                }
                OutlinedTextField(value = batteryText, onValueChange = {
                    if (it.length <= 3 && it.all { digit -> digit in '0'..'9' }) batteryText = it
                }, enabled = !pending, singleLine = true, isError = batteryText.isNotEmpty() && battery == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text("Minimum battery percent") },
                    supportingText = { Text(if (batteryText.isEmpty() || battery != null) "Leave blank for any battery level." else "Enter 1 to 100.") })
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
                    val timing = if (onError) "when the error occurs." else "when the files finish."
                    Text(when (effectiveMatch) {
                        LocalCompletionWatches.Rule.Match.ALL -> "Android must confirm every selected condition $timing"
                        LocalCompletionWatches.Rule.Match.ANY -> "Android must confirm at least one selected condition $timing"
                        LocalCompletionWatches.Rule.Match.NONE -> "Android must report every selected condition as unmet $timing"
                    })
                }
                Text("Then post one Android notification during this download session")
                val collectionName = collection.takeIf { it.length <= 256 }?.let(CollectionMembershipRules::cleanName)
                val validCollection = collection.isEmpty() || collectionName != null
                if (!onError && !offerHandoff && !webhookMode) {
                    OutlinedTextField(collection, { collection = it.take(257) },
                        enabled = !pending, isError = !validCollection, singleLine = true,
                        label = { Text("Also add to Collection (optional)") })
                    if (collection.isNotEmpty()) Text(if (collectionName == null) "Enter a valid Collection name."
                        else "After the notice, add this download to “$collectionName” on this device. No files move. Remove it later in Details.")
                }
                if (!onError && collection.isEmpty() && !webhookMode) FilterChip(selected = offerHandoff, onClick = { offerHandoff = !offerHandoff },
                    enabled = !pending, label = { Text("Offer delivery review") })
                if (!onError && collection.isEmpty() && !offerHandoff) FilterChip(selected = webhookMode,
                    onClick = { webhookMode = !webhookMode; webhookAction = null },
                    enabled = !pending, label = { Text("Send webhook after the notice") })
                if (webhookMode) androidx.compose.runtime.key(view, openReview) {
                    CompletionRuleWebhookFields(!pending, privacyRevision) { webhookAction = it }
                }
                if (offerHandoff) Text("After the notice, review the event and time in Automation history. Choose an app or an HTTPS webhook and confirm one send. Offers expire when Chunks restarts or history is cleared.")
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
                        notice = "Template applied to this preview. No notice was scheduled."
                    }
                }
                OutlinedButton(enabled = !pending && valid, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    checkSelection(openReview, ruleWithName(LocalCompletionWatches.Rule.SUGGESTED_NAME), checkOnly = true)
                }) { Text("Check current rule conditions") }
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
                        Text(if (onError) "Enable error rule" else "Enable completion rule")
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
                        }) { Text("Close rule preview") }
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
            notice = openNotificationSettings(host, channel) ?: "Review this download again after checking Android settings."
        }) { Text("Open completion notification settings") }
    }
}

internal val LocalCompletionWatches.Outcome.description get() = when (this) {
    LocalCompletionWatches.Outcome.COLLECTION_UNCONFIRMED -> "Notice submitted. Collection membership unconfirmed. Check Details before making changes."
    LocalCompletionWatches.Outcome.COLLECTION_CONFIRMED -> "Notice submitted. Collection membership verified."
    LocalCompletionWatches.Outcome.COLLECTION_SKIPPED -> "Notice submitted. Collection change skipped."
    LocalCompletionWatches.Outcome.FAILURE_UNVERIFIED -> "The engine error could not be confirmed."
    LocalCompletionWatches.Outcome.FAILURE_DELIVERED -> "Download error notice submitted to Android."
    LocalCompletionWatches.Outcome.FAILURE_DELIVERY_BLOCKED -> "The download error notice could not be posted."
    LocalCompletionWatches.Outcome.FAILURE_CONDITION_UNMET -> "Engine error confirmed. Device conditions were unmet or unavailable."
    LocalCompletionWatches.Outcome.FINISHED_WITHOUT_FAILURE -> "The download finished without a watched error."
    LocalCompletionWatches.Outcome.WATCHING -> "Waiting for the selected files to finish."
    LocalCompletionWatches.Outcome.HANDOFF_REVOKED -> "Notice submitted. App handoff revoked."
    LocalCompletionWatches.Outcome.HANDOFF_UNCERTAIN -> "Notice submitted. App handoff uncertain. No retry."
    LocalCompletionWatches.Outcome.HANDOFF_SUBMITTED -> "Notice and app handoff submitted to Android. Receipt by the app is unconfirmed."
    LocalCompletionWatches.Outcome.HANDOFF_BLOCKED -> "Notice submitted. App handoff was blocked before submission."
    LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN -> "Webhook delivery uncertain. No retry."
    LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED -> "Webhook acknowledged over HTTPS. Receiver action is unverified."
    LocalCompletionWatches.Outcome.WEBHOOK_UNACKNOWLEDGED -> "Webhook returned without acknowledging delivery. No retry."
    LocalCompletionWatches.Outcome.WEBHOOK_BLOCKED -> "Webhook stopped before submission."
    LocalCompletionWatches.Outcome.WEBHOOK_REVOKED -> "Webhook offer revoked."
    LocalCompletionWatches.Outcome.DELIVERED -> "Completion notice submitted to Android."
    LocalCompletionWatches.Outcome.DELIVERY_BLOCKED -> "Download finished. The completion notice could not be posted."
    LocalCompletionWatches.Outcome.CONDITION_UNMET -> "Download finished. The selected device condition group was unmet or unavailable."
    LocalCompletionWatches.Outcome.FILES_CHANGED -> "The selected files changed. Review the download before watching again."
    LocalCompletionWatches.Outcome.FILES_UNVERIFIED -> "The current file selection could not be verified."
    LocalCompletionWatches.Outcome.STOPPED -> "The download stopped before completing."
    LocalCompletionWatches.Outcome.TARGET_LOST -> "The watched download is no longer in this engine session."
    LocalCompletionWatches.Outcome.CANCELLED -> "The download rule was turned off."
}
