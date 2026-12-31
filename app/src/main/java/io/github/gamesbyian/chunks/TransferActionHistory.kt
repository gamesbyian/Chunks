package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val ACTION_HISTORY_TAG = "chunks.actions"
private const val SHOWN = 20

/** Every spelling a command for this one exact transfer may have used; a hybrid's v1 name is the same job there. */
internal fun UnifiedTransferKey.actionIdentities(): Set<String> =
    setOfNotNull(storedIdentity(), identity.v1, identity.v2)

/** Fixed words and UTC times only: no name, identifier, client address or path can enter the text. */
internal fun actionReport(actions: List<TransferAction>): String? {
    if (actions.isEmpty()) return null
    return buildList {
        add("Commands sent by Chunks")
        add("Recorded on this device. Times are in UTC. \"Confirmed\" means a later read showed the effect.")
        actions.asReversed().forEach {
            val where = if (it.environment == LOCAL_ENVIRONMENT) "this device" else "a remote client"
            add("${Instant.ofEpochMilli(it.at)} · $where · ${it.kind.label} · requested by ${it.origin.label} · ${it.result.label}")
        }
    }.joinToString("\n")
}

private val LOCAL_ENVIRONMENT = TransferActionStore.environmentKey(EnvironmentSnapshots.LOCAL.value)

@Composable
internal fun rememberTransferCommandHistory(transfer: UnifiedTransferKey): TransferActionStore.Detail? {
    val context = LocalContext.current
    val store = remember(context) { TransferActionStore.shared(context) }
    val revision by TransferActionStore.revision.collectAsState()
    // Reset before the asynchronous read when the transfer changes.
    return key(transfer, store) {
        produceState<TransferActionStore.Detail?>(null, revision) {
            value = withContext(Dispatchers.IO) { store.detail(transfer) }
        }.value
    }
}

/** F02.11: what Chunks asked for, kept apart from what was observed. It never offers to repeat a command. */
@Composable
internal fun TransferActionSection(rows: List<TransferAction>, copyOwner: DetailCopyOwner?) {
    if (rows.isEmpty()) return
    val lines = remember(rows) { rows.takeLast(SHOWN).asReversed().map { it.line() } }
    Card(Modifier.fillMaxWidth().testTag(ACTION_HISTORY_TAG)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Commands sent", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text("What Chunks on this device asked for. Commands from other apps or devices are not listed.",
                style = MaterialTheme.typography.bodySmall)
            SelectableDetailText(copyOwner, lines) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (rows.size > SHOWN) Text("${rows.size - SHOWN} earlier commands are in Options, Privacy & network.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** F13.14: the whole record, with its switch, Clear and a reviewed copy. */
@Composable
internal fun TransferActionHistoryOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember(context) { TransferActionStore.shared(context) }
    val revision by TransferActionStore.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var actions by remember { mutableStateOf<List<TransferAction>>(emptyList()) }
    var reviewing by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(revision) {
        val (on, rows) = withContext(Dispatchers.IO) { store.enabled to store.read() }
        enabled = on
        actions = rows
    }
    fun change(done: String, work: () -> Boolean) {
        if (busy) return
        busy = true
        clearing = false
        scope.launch {
            try {
                notice = if (withContext(Dispatchers.IO) { work() }) done else "The change could not be saved."
            } finally { busy = false }
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Command history", style = MaterialTheme.typography.titleMedium)
        Text("Keeps the last ${TransferActionStore.MAX_ROWS} commands Chunks sent, for up to 30 days, on this device only. " +
            "It includes changes to a client's own settings, but not the values. It holds no names, addresses or folders. Clearing it changes no transfer.",
            style = MaterialTheme.typography.bodySmall)
        val on = enabled
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$ACTION_HISTORY_TAG.enabled").toggleable(
            value = on == true, enabled = on != null && !busy, role = Role.Switch,
            onValueChange = { next -> change(if (next) "New commands will be recorded." else "Recording stopped.") {
                store.setEnabled(next)
            } }), verticalAlignment = Alignment.CenterVertically) {
            Text("Record commands", Modifier.weight(1f))
            ChunksSwitch(identity = "record-commands", checked = on == true, onCheckedChange = null, enabled = on != null && !busy)
        }
        if (actions.isEmpty()) Text("No commands recorded.", style = MaterialTheme.typography.bodyMedium)
        else ActionHistoryReview(actions, reviewing) { reviewing = it }
        if (actions.isNotEmpty() && !clearing) OutlinedButton(onClick = { clearing = true }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$ACTION_HISTORY_TAG.clear")) {
            Text("Clear command history…")
        }
        if (clearing) {
            Text("Erase all ${actions.size} recorded commands?")
            LocalTransferConfirmationActions(confirmLabel = "Clear history", cancelLabel = "Cancel", enabled = !busy,
                onConfirm = { change("Command history cleared.") { store.clear() } }, onCancel = { clearing = false })
        }
        notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        TransferSeenHistoryOptions()
    }
}

/** Shows the exact text before it can be copied. */
@Composable
private fun ActionHistoryReview(actions: List<TransferAction>, open: Boolean, onOpen: (Boolean) -> Unit) {
    OutlinedButton(onClick = { onOpen(!open) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$ACTION_HISTORY_TAG.review")) {
        Text(if (open) "Close command history" else "Review command history (${actions.size})")
    }
    if (!open) return
    val report = remember(actions) { actionReport(actions) } ?: return
    val clipboard = rememberInformationClipboard(report, sensitive = true) { true }
    SelectableInformation(clipboard) { Text(report, style = MaterialTheme.typography.bodyMedium) }
    ActionHistorySharing(report) { clipboard.copy(report) }
}

/** The same reviewed text as a file, for an app the person picks. */
@Composable
private fun ActionHistorySharing(report: String, copy: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shown by rememberUpdatedState(report)
    var busy by remember { mutableStateOf(false) }
    var failed by remember(report) { mutableStateOf(false) }
    ResponsiveActionGroup(maxColumns = 2) { cell ->
        OutlinedButton(onClick = copy, modifier = cell) { Text("Copy command history") }
        OutlinedButton(onClick = {
            if (!busy) {
                busy = true
                failed = false
                scope.launch {
                    try {
                        OwnedDiagnosticShare.shareReviewed(context, "chunks-command-history.txt",
                            report.toByteArray(Charsets.UTF_8), "text/plain", "command history") { shown == report }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failed = true
                    } finally { busy = false }
                }
            }
        }, enabled = !busy, modifier = cell.testTag("$ACTION_HISTORY_TAG.share")) {
            Text("Share command history as a file")
        }
    }
    if (failed) Text("The file could not be prepared. Nothing was shared.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
