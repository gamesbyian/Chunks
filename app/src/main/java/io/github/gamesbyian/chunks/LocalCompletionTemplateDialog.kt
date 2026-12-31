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
import io.github.gamesbyian.chunks.l10n.tr

internal fun Rule.templateDescription(fileCount: Int? = null): String {
    val conditions = checks(DeviceTransferConditions(null, null, null, null)).map { it.label }
    val filter = if (conditions.isEmpty()) tr("common.no_extra_conditions", "No extra conditions") else
        match.label + " · " + conditions.joinToString(", ")
    return (if (fileCount != null) tr("local_completion_template_dialog.at_least_selected_nonempty_files_verified",
        "At least {fileCount} selected nonempty files verified · ",
        fileCount) else if (onError) tr("local_completion_template_dialog.engine_error",
        "Engine error · ") else tr("local_completion_template_dialog.completion",
        "Completion · ")) + filter + if (offerHandoff) tr("local_completion_template_dialog.notify_and_offer_delivery_review",
        "\nNotify and offer delivery review") else tr("local_completion_template_dialog.notify_once",
        "\nNotify once")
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
        onClick = { if (current()) open = true }) { Text(if (draft != null && applyDraft == null) tr("local_completion_template_dialog.reuse_as_template",
            "Reuse as template") else tr("common.download_templates",
            "Download templates")) }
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
        if (rows == null) message = tr("local_completion_template_dialog.could_not_read_completion_templates",
            "Could not read completion templates.")
        loading = false
    }
    // Finish the initial read in the parent composition before creating a dialog window.
    if (loading) {
        Text(tr("local_completion_template_dialog.reading_templates", "Reading templates…"))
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
                message = if (result == null) tr("local_completion_template_dialog.could_not_confirm_templates_close_and_reopen",
                    "Could not confirm templates. Close and reopen to check.") else listOfNotNull(success, report).joinToString("\n")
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
        title = { Text(tr("local_completion_template_dialog.saved_download_templates", "Saved download templates")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("local_completion_template_dialog.use_a_template_only_with_the_same",
                    "Use a template only with the same event, either completion or a retryable download error. Saved templates stay " +
                    "on this device unless you copy them. They exclude names, credentials and recipients. A selection restriction " +
                    "stays on this device and is never copied. Each use requires a new preview and enable step."))
                feedback?.let { Text(it) }
                when {
                    saved == null -> Unit
                    editing -> CompletionTemplateEditor(original, imported, saved, !busy,
                        cancel = { editing = false; message = null },
                        test = { candidate ->
                            submit(tr("local_completion_template_dialog.last_test_no_action_scheduled",
                                "Last test · {templateDescription}\nNo action scheduled.",
                                candidate.templateDescription()), test = candidate) {
                                LocalCompletionTemplates.read(context)?.takeIf { it == saved }
                            }
                        },
                        save = { candidate ->
                            val previous = original
                            submit(tr("local_completion_template_dialog.template_saved_no_action_scheduled",
                                "Template saved. No action scheduled.")) {
                                if (previous == null) LocalCompletionTemplates.save(context, saved, candidate)
                                else LocalCompletionTemplates.edit(context, saved, previous, candidate)
                            }
                        })
                    deletion != null -> {
                        Text(deletion.rule.templateDescription())
                        Text(tr("local_completion_template_dialog.deleting_this_template_leaves_active_rules_unchanged",
                            "Deleting this template leaves active rules unchanged."))
                        OutlinedButton(enabled = !busy, onClick = {
                            submit(tr("local_completion_template_dialog.template_deleted", "Template deleted.")) { LocalCompletionTemplates.remove(context, saved, deletion) }
                        }) { Text(tr("local_completion_template_dialog.confirm_deletion", "Confirm deletion")) }
                        OutlinedButton(enabled = !busy, onClick = { removing = null }) { Text(tr("local_completion_template_dialog.keep_template",
                            "Keep template")) }
                    }
                    else -> {
                        if (draft != null) {
                            Text(tr("local_completion_template_dialog.current_preview", "Current preview"))
                            Text(draft.templateDescription())
                            when {
                                saved.any { it.rule == draft && it.selection == null } -> Text(tr("local_completion_template_dialog.already_saved",
                                    "Already saved."))
                                saved.any { it.rule == draft } -> Text(tr("local_completion_template_dialog.these_settings_are_saved_for_specific_selections",
                                    "These settings are saved for specific selections."))
                                saved.size >= LocalCompletionTemplates.LIMIT -> Text(tr("local_completion_template_dialog.delete_a_template_to_save_another",
                                    "Delete a template to save another."))
                                else -> OutlinedButton(enabled = !busy, onClick = {
                                    submit(tr("local_completion_template_dialog.template_saved", "Template saved.")) { LocalCompletionTemplates.save(context, saved, draft) }
                                }) { Text(tr("local_completion_template_dialog.save_as_template", "Save as template")) }
                            }
                            if (selection != null && saved.size < LocalCompletionTemplates.LIMIT &&
                                !LocalCompletionTemplates.bound(saved, draft, selection)) {
                                Text(tr("local_completion_template_dialog.keep_a_fingerprint_of_this_torrent_location",
                                    "Keep a fingerprint of this torrent, location and wanted files on this device. Other saved " +
                                    "templates stay unchanged."))
                                OutlinedButton(enabled = !busy, onClick = {
                                    submit(tr("local_completion_template_dialog.selection_saved_reopen_the_download_to_review",
                                        "Selection saved. Reopen the download to review and enable after restart.")) {
                                        LocalCompletionTemplates.saveSelection(context, saved, draft, selection)
                                    }
                                }) { Text(tr("local_completion_template_dialog.save_a_template_for_this_selection",
                                    "Save a template for this selection")) }
                            }
                        }
                        if (applyDraft == null && saved.size < LocalCompletionTemplates.LIMIT) {
                            OutlinedButton(enabled = !busy, onClick = {
                                original = null
                                imported = null
                                message = null
                                editing = true
                            }) { Text(tr("local_completion_template_dialog.create_completion_template", "Create completion template")) }
                            PasteCompletionTemplate(!busy) { candidate ->
                                if (current()) {
                                    original = null
                                    imported = candidate
                                    message = tr("local_completion_template_dialog.imported_preview_only_nothing_saved_or_enabled",
                                        "Imported preview only. Nothing saved or enabled.")
                                    editing = true
                                }
                            }
                        }
                        if (saved.isEmpty()) Text(tr("local_completion_template_dialog.no_saved_templates", "No saved templates."))
                        saved.forEachIndexed { index, row ->
                            Text(tr("local_completion_template_dialog.template",
                                "Template {index} · {templateDescription}",
                                index + 1, row.rule.templateDescription()))
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                if (applyDraft == null) OutlinedButton(enabled = !busy, onClick = {
                                    submit(tr("local_completion_template_dialog.template_conditions_only_no_action_scheduled",
                                        "Template {index} · Conditions only. No action scheduled.",
                                        index + 1), test = row.rule) {
                                        LocalCompletionTemplates.read(context)?.takeIf { it == saved }
                                    }
                                }, modifier = place) { Text(tr("local_completion_template_dialog.test_template",
                                    "Test template {index}",
                                    index + 1)) }
                                if (applyDraft == null) OutlinedButton(enabled = !busy, onClick = {
                                    imported = null
                                    original = row
                                    message = null
                                    editing = true
                                }, modifier = place) { Text(tr("local_completion_template_dialog.edit_template",
                                    "Edit template {index}",
                                    index + 1)) }
                            }
                            if (applyDraft == null) {
                                val clipboard = rememberInformationClipboard(row, sensitive = true) {
                                    open && current() && !busy && rows == saved && !editing && removing == null
                                }
                                OutlinedButton(enabled = !busy, onClick = {
                                    message = if (clipboard.copy(PortableCompletionTemplate.encode(row.rule)))
                                        tr("local_completion_template_dialog.copied_template_includes_the_event_conditions_and",
                                            "Copied template {index}. Includes the event, conditions and delivery review preference " +
                                            "only.",
                                            index + 1)
                                    else tr("local_completion_template_dialog.could_not_copy_this_template",
                                        "Could not copy this template.")
                                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_completion_template_dialog.copy_template",
                                    "Copy template {index}",
                                    index + 1)) }
                            }
                            val matches = remember(row, selection) { row.accepts(selection) }
                            if (row.selection != null) {
                                Text(when {
                                    selection == null -> tr("local_completion_template_dialog.restricted_to_a_saved_file_selection",
                                        "Restricted to a saved file selection.")
                                    matches -> tr("local_completion_template_dialog.this_torrent_location_and_wanted_files_match",
                                        "This torrent, location and wanted files match the saved selection.")
                                    else -> tr("local_completion_template_dialog.this_preview_differs_from_the_saved_selection",
                                        "This preview differs from the saved selection.")
                                })
                                if (applyDraft == null && saved.size < LocalCompletionTemplates.LIMIT &&
                                    saved.none { it.selection == null && it.rule == row.rule }) {
                                    Text(tr("local_completion_template_dialog.keep_the_existing_restriction_and_create_a",
                                        "Keep the existing restriction and create a separate disabled template without file details."))
                                    OutlinedButton(enabled = !busy, onClick = {
                                        submit(tr("local_completion_template_dialog.general_template_saved_the_original_selection_is",
                                            "General template saved. The original selection is unchanged.")) {
                                            LocalCompletionTemplates.copyForAnySelection(context, saved, row)
                                        }
                                    }) { Text(tr("local_completion_template_dialog.duplicate_template_for_any_selection",
                                        "Duplicate template {index} for any selection",
                                        index + 1)) }
                                }
                                if (applyDraft == null && saved.none { it.selection == null && it.rule == row.rule }) OutlinedButton(enabled = !busy, onClick = {
                                    submit(tr("local_completion_template_dialog.restriction_removed_no_rule_enabled",
                                        "Restriction removed. No rule enabled.")) {
                                        LocalCompletionTemplates.restrict(context, saved, row, null)
                                    }
                                }) { Text(tr("local_completion_template_dialog.allow_template_with_any_selection",
                                    "Allow template {index} with any selection",
                                    index + 1)) }
                            } else if (selection != null && row.rule.onError == onError &&
                                !LocalCompletionTemplates.bound(saved, row.rule, selection)) {
                                Text(tr("local_completion_template_dialog.save_a_fingerprint_of_this_torrent_location",
                                    "Save a fingerprint of this torrent, location and wanted files for later review. This does not " +
                                    "resume or enable a rule."))
                                if (saved.size < LocalCompletionTemplates.LIMIT) {
                                    OutlinedButton(enabled = !busy, onClick = {
                                        submit(tr("local_completion_template_dialog.selection_saved_separately_the_original_template_is",
                                            "Selection saved separately. The original template is unchanged.")) {
                                            LocalCompletionTemplates.saveSelection(context, saved, row.rule, selection)
                                        }
                                    }) { Text(tr("local_completion_template_dialog.duplicate_template_for_this_selection",
                                        "Duplicate template {index} for this selection",
                                        index + 1)) }
                                }
                                OutlinedButton(enabled = !busy, onClick = {
                                    submit(tr("local_completion_template_dialog.selection_saved_reopen_the_same_download_to",
                                        "Selection saved. Reopen the same download to review after restart.")) {
                                        LocalCompletionTemplates.restrict(context, saved, row, selection)
                                    }
                                }) { Text(tr("local_completion_template_dialog.restrict_template_to_this_selection",
                                    "Restrict template {index} to this selection",
                                    index + 1)) }
                            }
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                if (applyDraft != null && matches && row.rule.onError == onError) OutlinedButton(enabled = !busy, onClick = {
                                    submit("", row.rule) { LocalCompletionTemplates.read(context)?.takeIf { it == saved } }
                                }, modifier = place) { Text(tr("local_completion_template_dialog.use_template_in_preview",
                                    "Use template {index} in preview",
                                    index + 1)) }
                                OutlinedButton(enabled = !busy, onClick = { removing = row }, modifier = place) {
                                    Text(tr("local_completion_template_dialog.delete_template", "Delete template {index}", index + 1))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { OutlinedButton(enabled = !busy, onClick = { open = false }) { Text(tr("local_completion_template_dialog.close_templates",
            "Close templates")) } }
    )
}
