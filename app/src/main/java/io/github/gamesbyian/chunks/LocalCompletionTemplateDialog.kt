package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.LocalCompletionTemplates.Template
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun Rule.templateDescription(fileCount: Int? = null): String {
    val conditions = checks(DeviceTransferConditions(null, null, null, null)).map { it.label }
    val filter = if (conditions.isEmpty()) "No extra conditions" else
        match.label + " · " + conditions.joinToString(", ")
    return (if (fileCount != null) "At least $fileCount selected nonempty files verified · " else if (onError) "Engine error · " else "Completion · ") + filter + if (offerHandoff) "\nNotify and offer delivery review" else "\nNotify once"
}

@Composable
internal fun LocalCompletionTemplatePicker(
    enabled: Boolean = true,
    draft: Rule? = null,
    onError: Boolean = draft?.onError == true,
    selection: LocalCompletionTemplates.Selection? = null,
    applyDraft: ((Rule) -> Unit)? = null
) {
    val context = LocalContext.current.applicationContext
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var open by remember(policy, TransferPrivacyRuntime.visibilityRevision, enabled) { mutableStateOf(false) }
    fun current() = policy == TransferPrivacyPolicyStore.revision &&
        foreground == TransferPrivacyRuntime.lifecycleRevision && lifecycle.currentState == Lifecycle.State.RESUMED &&
        LocalCompletionNotices.activityVisible(context)
    OutlinedButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp),
        onClick = { if (current()) open = true }) { Text(if (draft != null && applyDraft == null) "Reuse as template" else "Download templates") }
    if (!open) return

    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<Template>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var imported by remember { mutableStateOf<Rule?>(null) }
    var original by remember { mutableStateOf<Template?>(null) }
    var removing by remember { mutableStateOf<Template?>(null) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(context) {
        rows = withContext(Dispatchers.IO) { LocalCompletionTemplates.read(context) }
        if (rows == null) message = "Could not read completion templates."
        loading = false
    }
    // Finish the initial read in the parent composition before creating a dialog window.
    if (loading) {
        Text("Reading templates…")
        return
    }
    fun submit(success: String, use: Rule? = null, test: Rule? = null, operation: () -> List<Template>?) {
        if (busy || !current()) return
        busy = true
        scope.launch {
            try {
                val (result, report) = withContext(Dispatchers.IO) {
                    val fresh = operation()
                    val report = if (test != null && fresh != null) {
                        test.conditionReport(test.checks(DeviceTransferConditions.read(context), selection?.bytes)).joinToString("\n")
                    } else null
                    fresh to report
                }
                if (!current()) return@launch
                rows = result
                removing = null
                if (test == null) editing = false
                message = if (result == null) "Could not confirm templates. Close and reopen to check." else listOfNotNull(success, report).joinToString("\n")
                if (result != null && use != null && use.onError == onError) {
                    open = false
                    applyDraft?.invoke(use)
                }
            } finally {
                busy = false
            }
        }
    }
    val feedback = message
    val saved = rows
    val deletion = removing
    ReviewableAlertDialog(
        onDismissRequest = { if (!busy) open = false },
        title = { Text("Saved download templates") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Use a template only with the same event, either completion or a retryable download error. Saved templates stay on this device unless you copy them. They exclude names, credentials and recipients. A selection restriction stays on this device and is never copied. Each use requires a new preview and enable step.")
                feedback?.let { Text(it) }
                when {
                    saved == null -> Unit
                    editing -> CompletionTemplateEditor(original, imported, saved, !busy,
                        cancel = { editing = false; message = null },
                        test = { candidate ->
                            submit("Last test · " + candidate.templateDescription() + "\nNo action scheduled.", test = candidate) {
                                LocalCompletionTemplates.read(context)?.takeIf { it == saved }
                            }
                        },
                        save = { candidate ->
                            val previous = original
                            submit("Template saved. No action scheduled.") {
                                if (previous == null) LocalCompletionTemplates.save(context, saved, candidate)
                                else LocalCompletionTemplates.edit(context, saved, previous, candidate)
                            }
                        })
                    deletion != null -> {
                        Text(deletion.rule.templateDescription())
                        Text("Deleting this template leaves active rules unchanged.")
                        OutlinedButton(enabled = !busy, onClick = {
                            submit("Template deleted.") { LocalCompletionTemplates.remove(context, saved, deletion) }
                        }) { Text("Confirm deletion") }
                        OutlinedButton(enabled = !busy, onClick = { removing = null }) { Text("Keep template") }
                    }
                    else -> {
                        if (draft != null) {
                            Text("Current preview")
                            Text(draft.templateDescription())
                            when {
                                saved.any { it.rule == draft && it.selection == null } -> Text("Already saved.")
                                saved.any { it.rule == draft } -> Text("These settings are saved for specific selections.")
                                saved.size >= LocalCompletionTemplates.LIMIT -> Text("Delete a template to save another.")
                                else -> OutlinedButton(enabled = !busy, onClick = {
                                    submit("Template saved.") { LocalCompletionTemplates.save(context, saved, draft) }
                                }) { Text("Save as template") }
                            }
                            if (selection != null && saved.size < LocalCompletionTemplates.LIMIT &&
                                !LocalCompletionTemplates.bound(saved, draft, selection)) {
                                Text("Keep a fingerprint of this torrent, location and wanted files on this device. Other saved templates stay unchanged.")
                                OutlinedButton(enabled = !busy, onClick = {
                                    submit("Selection saved. Reopen the download to review and enable after restart.") {
                                        LocalCompletionTemplates.saveSelection(context, saved, draft, selection)
                                    }
                                }) { Text("Save a template for this selection") }
                            }
                        }
                        if (applyDraft == null && saved.size < LocalCompletionTemplates.LIMIT) {
                            OutlinedButton(enabled = !busy, onClick = {
                                original = null
                                imported = null
                                message = null
                                editing = true
                            }) { Text("Create completion template") }
                            PasteCompletionTemplate(!busy) { candidate ->
                                if (current()) {
                                    original = null
                                    imported = candidate
                                    message = "Imported preview only. Nothing saved or enabled."
                                    editing = true
                                }
                            }
                        }
                        if (saved.isEmpty()) Text("No saved templates.")
                        saved.forEachIndexed { index, row ->
                            Text("Template ${index + 1} · ${row.rule.templateDescription()}")
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                if (applyDraft == null) OutlinedButton(enabled = !busy, onClick = {
                                    submit("Template ${index + 1} · Conditions only. No action scheduled.", test = row.rule) {
                                        LocalCompletionTemplates.read(context)?.takeIf { it == saved }
                                    }
                                }, modifier = place) { Text("Test template ${index + 1}") }
                                if (applyDraft == null) OutlinedButton(enabled = !busy, onClick = {
                                    imported = null
                                    original = row
                                    message = null
                                    editing = true
                                }, modifier = place) { Text("Edit template ${index + 1}") }
                            }
                            if (applyDraft == null) {
                                val clipboard = rememberInformationClipboard(row, sensitive = true) {
                                    open && current() && !busy && rows == saved && !editing && removing == null
                                }
                                OutlinedButton(enabled = !busy, onClick = {
                                    message = if (clipboard.copy(PortableCompletionTemplate.encode(row.rule)))
                                        "Copied template ${index + 1}. Includes the event, conditions and delivery review preference only."
                                    else "Could not copy this template."
                                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy template ${index + 1}") }
                            }
                            val matches = remember(row, selection) { row.accepts(selection) }
                            if (row.selection != null) {
                                Text(when {
                                    selection == null -> "Restricted to a saved file selection."
                                    matches -> "This torrent, location and wanted files match the saved selection."
                                    else -> "This preview differs from the saved selection."
                                })
                                if (applyDraft == null && saved.size < LocalCompletionTemplates.LIMIT &&
                                    saved.none { it.selection == null && it.rule == row.rule }) {
                                    Text("Keep the existing restriction and create a separate disabled template without file details.")
                                    OutlinedButton(enabled = !busy, onClick = {
                                        submit("General template saved. The original selection is unchanged.") {
                                            LocalCompletionTemplates.copyForAnySelection(context, saved, row)
                                        }
                                    }) { Text("Duplicate template ${index + 1} for any selection") }
                                }
                                if (applyDraft == null && saved.none { it.selection == null && it.rule == row.rule }) OutlinedButton(enabled = !busy, onClick = {
                                    submit("Restriction removed. No rule enabled.") {
                                        LocalCompletionTemplates.restrict(context, saved, row, null)
                                    }
                                }) { Text("Allow template ${index + 1} with any selection") }
                            } else if (selection != null && row.rule.onError == onError &&
                                !LocalCompletionTemplates.bound(saved, row.rule, selection)) {
                                Text("Save a fingerprint of this torrent, location and wanted files for later review. This does not resume or enable a rule.")
                                if (saved.size < LocalCompletionTemplates.LIMIT) {
                                    OutlinedButton(enabled = !busy, onClick = {
                                        submit("Selection saved separately. The original template is unchanged.") {
                                            LocalCompletionTemplates.saveSelection(context, saved, row.rule, selection)
                                        }
                                    }) { Text("Duplicate template ${index + 1} for this selection") }
                                }
                                OutlinedButton(enabled = !busy, onClick = {
                                    submit("Selection saved. Reopen the same download to review after restart.") {
                                        LocalCompletionTemplates.restrict(context, saved, row, selection)
                                    }
                                }) { Text("Restrict template ${index + 1} to this selection") }
                            }
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                if (applyDraft != null && matches && row.rule.onError == onError) OutlinedButton(enabled = !busy, onClick = {
                                    submit("", row.rule) { LocalCompletionTemplates.read(context)?.takeIf { it == saved } }
                                }, modifier = place) { Text("Use template ${index + 1} in preview") }
                                OutlinedButton(enabled = !busy, onClick = { removing = row }, modifier = place) {
                                    Text("Delete template ${index + 1}")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { OutlinedButton(enabled = !busy, onClick = { open = false }) { Text("Close templates") } }
    )
}
