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
    fun recover(chosen: LocalCompletionTemplates.Template?, durable: Boolean = false, resume: DurableDownloadNotices.Entry? = null) {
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
                            DurableDownloadNotices.enable(context, chosen, observation) {
                                active() && LocalCompletionNotices.allowed(context)
                            }
                        }
                        if (active()) message = if (saved) "One notice saved across restarts. Manage it in Automation."
                            else "Could not save. Check notification permission and existing notices in Automation."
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
        Text(entry.rule.templateDescription())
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
            OutlinedButton({ recover(row, durable = true) }, button, enabled = enabled && !busy) {
                Text("Enable notice ${index + 1} across restarts")
            }
        }
    }
}
