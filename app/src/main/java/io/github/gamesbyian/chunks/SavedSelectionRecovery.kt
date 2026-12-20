package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.*

/** Match a disabled preset against a new native registration. This never reconstructs a live watch. */
@Composable
internal fun SavedSelectionRecovery(key: LocalCompletionWatches.Key, completed: Boolean,
    enabled: Boolean, readSelection: () -> LocalCompletionObservation?,
    apply: (LocalCompletionWatches.Rule, LocalCompletionObservation) -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val privacy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(enabled)
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var matches by remember { mutableStateOf(emptyList<LocalCompletionTemplates.Template>()) }
    var paused by remember(key) { mutableStateOf(emptyList<DurableDownloadNotices.Entry>()) }
    val revision by DurableDownloadNotices.revision.collectAsState()
    var available by remember { mutableStateOf(false) }
    LaunchedEffect(key, revision) {
        paused = emptyList()
        available = withContext(Dispatchers.IO) {
            LocalCompletionNotices.activityVisible(context) &&
                (LocalCompletionTemplates.read(context)?.any { it.selection != null } == true ||
                    DurableDownloadNotices.read(context)?.any { it.state == DurableDownloadNotices.State.PAUSED } == true)
        }
    }
    if (!available) return
    val button = Modifier.heightIn(min = 48.dp)
    fun active() = latest && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        privacy == TransferPrivacyPolicyStore.revision && lifecycle.currentState == Lifecycle.State.RESUMED &&
        LocalCompletionNotices.activityVisible(context)
    fun recover(chosen: LocalCompletionTemplates.Template?, durable: Boolean = false, resume: DurableDownloadNotices.Entry? = null, collection: String? = null, ratioPercent: Int? = null, uploadedMiB: Int? = null, fileCount: Int? = null, nickname: String? = null, either: Boolean = false) {
        if (busy || !active() || chosen != null && chosen !in matches) return
        if (resume != null && resume !in paused) return
        paused = emptyList()
        busy = true
        matches = emptyList()
        message = null
        scope.launch {
            try {
                val (observation, rows, stopped) = withContext(Dispatchers.IO) {
                    check(active())
                    val saved = checkNotNull(LocalCompletionTemplates.read(context))
                    val observed = checkNotNull(readSelection())
                    val status = observed.status
                    check(active() && LocalCompletionWatches.key(status) == key && observed.selectedFiles.isNotEmpty())
                    if (completed) check(LocalCompletionWatches.completed(status) && observed.verifiedFilesComplete)
                    else check(LocalCompletionWatches.canWatch(status))
                    val selection = LocalCompletionTemplates.Selection(key, status.wantedBytes, observed.selectedFiles)
                    val exact = saved.filter { it.selection != null && it.accepts(selection) }
                    check(saved == LocalCompletionTemplates.read(context))
                    Triple(observed, exact, DurableDownloadNotices.read(context).orEmpty().filter {
                        DurableDownloadNotices.matches(it, observed)
                    })
                }
                if (!active()) return@launch
                if (chosen == null && resume == null && !completed) paused = stopped
                when {
                    resume != null -> {
                        val saved = resume in stopped && !completed && withContext(Dispatchers.IO) {
                            DurableDownloadNotices.resume(context, resume, observation) {
                                active() && LocalCompletionNotices.allowed(context)
                            }
                        }
                        if (active()) message = if (saved) "Waiting for a new event. No past notification was replayed."
                            else "Could not resume. Check permission, rule and selection again."
                    }
                    chosen != null && chosen !in rows -> message = "The template or selected files changed. Check again."
                    rows.isEmpty() -> message = "No template matches this torrent, location and selected files."
                    completed -> {
                        message = "Selected files verified complete now. This cannot confirm when they finished or whether a notice was delivered. Nothing was replayed."
                        matches = rows
                    }
                    chosen != null && durable -> {
                        val saved = withContext(Dispatchers.IO) {
                            DurableDownloadNotices.enable(context, chosen, observation, collection, ratioPercent, uploadedMiB, fileCount, nickname, either) {
                                active() && LocalCompletionNotices.allowed(context)
                            }
                        }
                        if (active()) message = if (saved) "One notice saved across restarts. Manage it in Automation."
                            else "Could not save. Check Collection membership, notification permission and existing notices in Automation."
                    }
                    chosen != null && LocalCompletionNotices.allowed(context) -> apply(chosen.rule, observation)
                    chosen != null -> message = "Check notification permission before restoring this rule."
                    else -> {
                        matches = rows
                        message = "These disabled templates match the current selection. Review one before enabling. No previous action will be replayed."
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (active()) message = "Could not confirm the download and saved selections. Refresh and try again."
            } finally { busy = false }
        }
    }
    OutlinedButton({ recover(null) }, button, enabled = enabled && !busy) {
        Text(if (busy) "Checking saved rules…" else "Find rules saved for this selection")
    }
    message?.let { Text(it) }
    paused.forEach { entry ->
        Text(entry.displayName)
        Text(entry.rule.templateDescription(entry.fileCount))
        entry.uploadSummary()?.let { Text(it) }
        entry.collection?.let { Text("Requires exact Local Collection · $it") }
        Text("Only future observations count. This notice stays enabled across restarts and re-adds.")
        OutlinedButton({ recover(null, resume = entry) }, button, enabled = enabled && !busy) {
            Text("Resume notice ${entry.id.toString().take(8)}")
        }
    }
    matches.forEachIndexed { index, row ->
        Text(row.rule.templateDescription())
        if (!completed) OutlinedButton({ recover(row) }, button, enabled = enabled && !busy) {
            Text("Review matching rule ${index + 1}")
        }
        if (!completed) {
            Text("Save an independent one-time notice for this torrent, folder and file selection. " +
                "It waits across restarts and re-adds until the Local service observes the event. " +
                "Changing the template will not change this notice. Cancel it in Automation.")
            if (row.rule.offerHandoff) Text("After a successful notice, Automation history offers a one-time app or webhook review. " +
                "Choose a recipient and confirm before sending. No recipient or credential is saved. Restarting clears the offer.")
            androidx.compose.runtime.key(key, row) {
                var name by remember { mutableStateOf("") }
                val required = io.github.gamesbyian.chunks.model.CollectionMembershipRules.cleanName(name)
                androidx.compose.material3.OutlinedTextField(name, { name = it },
                    enabled = enabled && !busy, singleLine = true,
                    label = { Text("Require Local Collection (optional)") })
                Text("Enter an existing name exactly, including case. This extra requirement applies even with Any or None. " +
                    "The name stays on this device. Missing or unconfirmed membership at the event skips the notice.")
                var files by remember { mutableStateOf("") }
                val goal = files.toIntOrNull()?.takeIf { it in 1..10000 }
                val suggestion = DurableDownloadNotices.suggestion(row.rule.onError, goal)
                var nickname by remember(privacy, foreground) { mutableStateOf<String?>(null) }
                val label = nickname ?: suggestion
                val valid = DurableDownloadNotices.validLabel(label)
                NoticeNameField(label, enabled && !busy) { nickname = it }
                if (!row.rule.onError && !row.rule.offerHandoff) {
                    androidx.compose.material3.OutlinedTextField(files, { value ->
                        if (value.length <= 5 && value.all { it in '0'..'9' }) files = value
                    }, enabled = enabled && !busy, singleLine = true, isError = files.isNotEmpty() && goal == null,
                        label = { Text("Notify earlier at this verified file count (optional)") })
                    Text("Count selected nonempty files whose pieces all verify. Choose a count above the current total verified, " +
                        "up to the number selected. This notice uses the template conditions at that point, even if other files are unfinished. " +
                        "The service checks about every 15 seconds while downloading. No delivery action.")
                }
                var upload by remember { mutableStateOf("") }
                val minimum = upload.toIntOrNull()?.takeIf { it > 0 }
                var ratio by remember { mutableStateOf("") }
                val percent = ratio.toIntOrNull()?.takeIf { it in 1..10000 }
                var either by remember(minimum, percent, files) { mutableStateOf(false) }
                if (!row.rule.onError && files.isEmpty()) {
                    androidx.compose.material3.OutlinedTextField(upload, { value ->
                        if (value.length <= 10 && value.all { it in '0'..'9' }) upload = value
                    }, enabled = enabled && !busy, singleLine = true, isError = upload.isNotEmpty() && minimum == null,
                        label = { Text("Minimum uploaded MiB (optional)") })
                    Text("Whole MiB across this job’s lifetime, including uploads before this rule. " +
                        "Both targets are required by default when set.")
                    androidx.compose.material3.OutlinedTextField(ratio, { value ->
                        if (value.length <= 5 && value.all { it in '0'..'9' }) ratio = value
                    }, enabled = enabled && !busy, singleLine = true, isError = ratio.isNotEmpty() && percent == null,
                        label = { Text("Wait for upload ratio in percent (optional)") })
                    Text("1–10000. At 100% this job must have uploaded at least as many bytes as it downloaded. " +
                        "Zero downloaded bytes cannot meet the ratio. Verified completion is always required. " +
                        "Other conditions apply then. A paused seed may never reach the target. Seeding settings stay unchanged.")
                    if (minimum != null && percent != null) {
                        androidx.compose.material3.FilterChip(either, { either = !either },
                            enabled = enabled && !busy, label = { Text("Accept either upload target") })
                        Text("At completion or later, both readings must confirm " +
                            if (either) "the same target or both." else "both targets.")
                    }
                }
                val draftValid = valid && (name.isEmpty() || required == name) &&
                    if (files.isNotEmpty()) goal != null else (upload.isEmpty() || minimum != null) && (ratio.isEmpty() || percent != null)
                if (draftValid) {
                    val draft = DurableDownloadNotices.Draft(required, percent.takeIf { goal == null },
                        minimum.takeIf { goal == null }, goal, nickname, either && goal == null)
                    androidx.compose.runtime.key(draft, foreground, privacy) {
                        TestSavedNotice(row, key, draft, enabled && !busy, readSelection, ::active)
                    }
                }
                if (files.isNotEmpty()) OutlinedButton({
                    if (goal != null) recover(row, durable = true, collection = required, nickname = nickname, fileCount = goal)
                }, button, enabled = enabled && !busy && valid && goal != null && (name.isEmpty() || required == name)) {
                    Text("Enable file count notice across restarts")
                }
                else OutlinedButton({ recover(row, durable = true, collection = required, nickname = nickname, ratioPercent = percent, uploadedMiB = minimum, either = either) }, button,
                    enabled = enabled && !busy && valid && (upload.isEmpty() || minimum != null) && (ratio.isEmpty() || percent != null) && (name.isEmpty() || required == name)) {
                    Text("Enable notice ${index + 1} across restarts" + (required?.let { " · Only in $it" } ?: ""))
                }
            }
        }
    }
}

@Composable
internal fun NoticeNameField(label: String, enabled: Boolean, change: (String) -> Unit) {
    androidx.compose.material3.OutlinedTextField(label, change, singleLine = true,
        enabled = enabled, isError = !DurableDownloadNotices.validLabel(label),
        label = { Text("Notice name") })
    Text("Use 1–48 characters without leading or trailing spaces. This name stays in Chunks on this device. Leave out secrets.")
}


@Composable
private fun TestSavedNotice(template: LocalCompletionTemplates.Template, expected: LocalCompletionWatches.Key,
                            draft: DurableDownloadNotices.Draft, enabled: Boolean,
                            readSelection: () -> LocalCompletionObservation?, active: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    OutlinedButton({
        if (!testing && active()) {
            testing = true
            report = null
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        if (!active()) return@withContext null
                        val sample = readSelection() ?: return@withContext null
                        if (LocalCompletionWatches.key(sample.status) != expected) return@withContext null
                        DurableDownloadNotices.preview(context, template, sample, draft) { job.isActive && active() }
                    }
                    if (active()) report = result ?: "Cannot arm this draft. Check running job, selection, Collection, file count and existing notices."
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { if (active()) report = "Could not test this notice. Nothing was saved." }
                finally { testing = false }
            }
        }
    }, enabled = enabled && !testing) { Text(if (testing) "Reading Local job…" else "Test this notice without saving") }
    if (enabled) report?.let { Text(it) }
}
