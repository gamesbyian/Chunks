package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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

@Composable
internal fun LocalCompletionAutomationOptions(openTransfers: (() -> Unit)?) {
    val context = LocalContext.current.applicationContext
    val visible = remember(context, TransferPrivacyPolicyStore.revision) {
        LocalCompletionNotices.activityVisible(context)
    }
    if (!visible) {
        Text("Completion rules and their activity are hidden by the device transfer privacy setting.")
        return
    }
    Text("Choose a running device download in Transfers to preview a completion or engine error rule.")
    openTransfers?.let {
        OutlinedButton(onClick = it, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Choose a download for a new rule")
        }
    }
    Text("Each rule can post one notification during the current app process. History shows recent anonymous results.")
    val entries by LocalCompletionNotices.watches.centre.collectAsState()
    val active = entries.filter { it.outcome.active }
    val revision by LocalCompletionNotices.historyRevision.collectAsState()
    val templateRevision by LocalCompletionNotices.templatesRevision.collectAsState()
    val scope = rememberCoroutineScope()
    val dates = remember(context) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var history by remember(context) { mutableStateOf<List<LocalCompletionHistoryStore.Receipt>?>(null) }
    var reading by remember(context) { mutableStateOf(true) }
    var clearing by remember(context) { mutableStateOf(false) }
    var error by remember(context) { mutableStateOf<String?>(null) }
    var ruleReview by remember { mutableStateOf<LocalCompletionWatches.ActiveReview?>(null) }
    var templates by remember(context) { mutableStateOf<List<LocalCompletionHistoryStore.Template>?>(null) }
    var loadingTemplates by remember(context) { mutableStateOf(true) }
    var deletingTemplate by remember { mutableStateOf(false) }
    var confirmDeleteTemplate by remember { mutableStateOf<LocalCompletionHistoryStore.Template?>(null) }
    LaunchedEffect(context, revision) {
        history = withContext(Dispatchers.IO) { LocalCompletionNotices.readHistory(context) }
        reading = false
    }
    LaunchedEffect(context, templateRevision) {
        templates = withContext(Dispatchers.IO) { LocalCompletionNotices.readTemplates(context) }
        loadingTemplates = false
    }

    Text("Saved rule templates", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    when {
        loadingTemplates -> Text("Reading saved templates…")
        templates == null -> Text("Saved templates are unavailable.")
        templates.orEmpty().isEmpty() -> Text("Save a template from the rule preview in Transfer details.")
        else -> {
            Text("Apply a template in a download’s rule preview and confirm the selected files to enable it.")
            templates.orEmpty().forEach { template ->
                Text(template.rule.name, style = MaterialTheme.typography.titleSmall)
                Text(buildList {
                    add(template.rule.event.label)
                    add(template.rule.conditionSummary())
                    add("Post one Android notification")
                    if (template.rule.offerWebhook) add("Prepare a webhook for review")
                    if (template.rule.offerAndroidApp) add("Prepare an Android app handoff")
                    if (template.rule.offerPlexScan) add("Offer a Plex library scan")
                }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !deletingTemplate, onClick = { confirmDeleteTemplate = template },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Delete template") }
            }
        }
    }
    confirmDeleteTemplate?.let { template ->
        AlertDialog(onDismissRequest = { confirmDeleteTemplate = null },
            title = { Text("Delete ${template.rule.name}?") },
            text = { Text("This removes the template from future completion reviews.") },
            confirmButton = { TextButton(onClick = {
                confirmDeleteTemplate = null
                deletingTemplate = true
                error = null
                scope.launch {
                    try {
                        if (!withContext(Dispatchers.IO) { LocalCompletionNotices.deleteTemplate(context, template) })
                            error = "The saved template could not be deleted."
                    } finally {
                        deletingTemplate = false
                    }
                }
            }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDeleteTemplate = null }) { Text("Cancel") } })
    }

    Text("My rules", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    if (active.isEmpty()) Text("No active download rules.")
    active.forEach { rule ->
        Text("${rule.activeName ?: "Download rule"} (rule ${rule.id}). ${rule.event.label}.")
        OutlinedButton(onClick = {
            if (LocalCompletionNotices.activityVisible(context)) {
                ruleReview = LocalCompletionNotices.watches.reviewRule(rule.id)
            }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review rule ${rule.id}") }
        OutlinedButton(
            onClick = {
                if (LocalCompletionNotices.activityVisible(context)) {
                    LocalCompletionNotices.watches.cancelRule(rule.id)
                    scope.launch(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
                }
            },
            modifier = Modifier.heightIn(min = 48.dp)
        ) { Text("Turn off rule ${rule.id}") }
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

    CompletionWebhookOptions()
    CompletionAndroidAppOptions()
    CompletionPlexOptions()
    Text("History", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    val receipts = history
    when {
        reading -> Text("Reading recent rule activity…")
        receipts == null -> Text("Saved rule history is unavailable.")
        receipts.isEmpty() -> Text("No recent rule activity.")
        else -> receipts.forEach { receipt ->
            Text("${dates.format(Date(receipt.recordedAt))}. ${receipt.outcome.description}")
        }
    }
    if (!reading && !receipts.isNullOrEmpty()) {
        CopyCompletionHistory(receipts, revision, clearing)
    }
    error?.let { Text(it) }
    if (!reading && (receipts == null || receipts.isNotEmpty())) OutlinedButton(
        enabled = !clearing,
        onClick = {
            if (clearing) return@OutlinedButton
            clearing = true
            error = null
            scope.launch {
                try {
                    val cleared = withContext(Dispatchers.IO) { LocalCompletionNotices.clearHistory(context) }
                    if (!cleared) error = "Rule history could not be cleared."
                } finally {
                    clearing = false
                }
            }
        },
        modifier = Modifier.heightIn(min = 48.dp)
    ) { Text("Clear rule history") }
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
            add(rule.name)
            add("Scope · This device, current download session")
            add(if (rule.event == LocalCompletionWatches.Event.COMPLETION) "When · The selected files are verified complete"
                else "When · A fresh engine read confirms a download error")
            add("Selection · ${reviewed.selectedFiles} files · ${reviewed.selectedBytes} bytes")
            if (conditions.isEmpty()) add("Only if · No extra conditions")
            else {
                add("Only if · ${rule.match.label}")
                addAll(conditions)
            }
            add("Then · Post one Android notification")
            reviewed.collectionName?.let { add("Then · Add to Collection $it on this device") }
            if (rule.offerWebhook) add("Then · Prepare a webhook for review")
            if (rule.offerAndroidApp) add("Then · Prepare an Android app handoff")
            if (rule.offerPlexScan) add("Then · Offer a Plex library scan")
        }.joinToString("\n")
    }
    val clipboard = rememberInformationClipboard(reviewed, sensitive = true, authorized = isCurrent)
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Active download rule") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { SelectableInformation(clipboard) { Text(report) } } },
        confirmButton = { OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Copy active rule")
        } },
        dismissButton = { OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Done") } }
    )
}

@Composable
private fun CopyCompletionHistory(
    receipts: List<LocalCompletionHistoryStore.Receipt>,
    revision: Long,
    clearing: Boolean
) {
    val context = LocalContext.current.applicationContext
    var open by remember(revision, receipts) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = !clearing,
        modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Review rule history copy")
    }
    if (open) {
        val report = remember(receipts) {
            receipts.joinToString("\n") { "${Instant.ofEpochMilli(it.recordedAt)} · ${it.outcome.description}" }
        }
        val clipboard = rememberInformationClipboard(receipts, sensitive = true) {
            open && !clearing && LocalCompletionNotices.historyRevision.value == revision &&
                LocalCompletionNotices.readHistory(context) == receipts
        }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Anonymous rule history") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectableInformation(clipboard) { Text(report) }
                }
            },
            confirmButton = { TextButton(onClick = { clipboard.copy(report) }) { Text("Copy rule history") } },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Done") } }
        )
    }
}
