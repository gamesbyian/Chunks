package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import io.github.gamesbyian.chunks.model.TransferChangeRecords
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class HistoryPrompt(val edit: TransferObservationHistoryStore.Edit, val generation: String)

/** Plain-language lines, newest change first. [time] formats an epoch time for display. */
internal fun changeRecordLines(snapshot: TransferChangeRecord.Snapshot, time: (Long) -> String = ::outcomeTime): List<String> {
    val since = snapshot.firstSeenAt ?: return listOf("No current read yet, so nothing has been watched.")
    if (snapshot.changes.isEmpty()) return listOf("No change seen since ${time(since)}.")
    return snapshot.changes.asReversed().map { "${time(it.atEpochMillis)}: ${it.text}." } +
        (if (snapshot.dropped > 0) listOf("${snapshot.dropped} older changes are no longer kept.") else emptyList()) +
        "Watching since ${time(since)}."
}

/**
 * F02.11 and F08.13: observed changes for the exact transfer from current Details reads only.
 * Saving those observations across app starts is an independent, device-local opt-in.
 */
@Composable
internal fun TransferChangeRecordSection(
    detail: UnifiedTransferDetail,
    commands: TransferActionStore.Detail?,
    ownerScope: String? = null,
    copyOwner: DetailCopyOwner? = null
) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { TransferObservationHistoryStore(context) }
    val coroutineScope = rememberCoroutineScope()
    val infoHash = detail.key.storedIdentity()
    val owner = detail.key to ownerScope
    val visibleOwner by rememberUpdatedState(owner)
    val policy = TransferPrivacyPolicyStore.revision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    fun authorized() = ownerScope != null && visibleOwner == owner &&
        policy == TransferPrivacyPolicyStore.revision && visibility == TransferPrivacyRuntime.visibilityRevision
    var revision by remember(detail.key, ownerScope) { mutableIntStateOf(0) }
    var history by remember(owner, policy, visibility) { mutableStateOf<TransferObservationHistoryStore.History?>(null) }
    var loaded by remember(owner, policy, visibility) { mutableStateOf(false) }
    var writing by remember(owner, policy, visibility) { mutableStateOf(false) }
    var notice by remember(owner, policy, visibility) { mutableStateOf<String?>(null) }
    var prompt by remember(owner, policy, visibility) { mutableStateOf<HistoryPrompt?>(null) }
    LaunchedEffect(owner, policy, visibility, detail.observedAtEpochMillis, detail.readState, writing) {
        if (TransferChangeRecords.record(detail, ownerScope)) revision++
        if (ownerScope == null || writing || !authorized()) return@LaunchedEffect
        val snapshot = TransferChangeRecords.of(detail.key, ownerScope).snapshot()
        try {
            val at = detail.observedAtEpochMillis.takeIf { detail.readState == TransferDetailReadState.CURRENT }
            val observed = withContext(Dispatchers.IO) {
                val task = currentCoroutineContext()
                store.observe(ownerScope, infoHash, at, snapshot.changes) { task.isActive && authorized() }
            }
            if (authorized()) {
                history = observed
                loaded = true
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (authorized()) {
                history = null
                loaded = false
                notice = "Saved observations could not be read."
            }
        }
    }
    fun edit(action: TransferObservationHistoryStore.Edit, expected: String?) {
        val scope = ownerScope ?: return
        if (!loaded || writing || !authorized()) return
        writing = true
        prompt = null
        notice = null
        coroutineScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    val task = currentCoroutineContext()
                    store.edit(scope, infoHash, expected, action) { task.isActive && authorized() }
                }
                if (!authorized()) return@launch
                history = updated
                notice = when (action) {
                    TransferObservationHistoryStore.Edit.ENABLE -> "New observations will be saved on this device."
                    TransferObservationHistoryStore.Edit.CLEAR -> "Saved observations cleared."
                    TransferObservationHistoryStore.Edit.DISABLE -> "Saving stopped and saved observations cleared."
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (authorized()) notice = "The saved history change could not be confirmed."
            } finally {
                writing = false
            }
        }
    }
    val snapshot = remember(detail.key, ownerScope, revision) { TransferChangeRecords.of(detail.key, ownerScope).snapshot() }
    val saved = history.takeIf { authorized() }
    val lines = remember(snapshot, saved) {
        when {
            saved == null -> changeRecordLines(snapshot)
            saved.changes.isEmpty() -> listOf("No saved observations yet.")
            else -> saved.changes.asReversed().map { "${outcomeTime(it.atEpochMillis)}: ${it.text}." }
        }
    }
    val recordCopy = copyOwner?.takeIf { detail.readState == TransferDetailReadState.CURRENT &&
        !writing && prompt == null }?.let { owner ->
        DetailCopyOwner(owner.generation to saved?.generation) {
            !writing && prompt == null && history == saved && owner.current() &&
                if (saved != null) {
                    ownerScope != null && runCatching { store.confirmsReview(ownerScope, infoHash, saved) }.getOrDefault(false)
                } else {
                    val current = TransferChangeRecords.of(detail.key, ownerScope).snapshot()
                    changeRecordLines(current) == lines
                }
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Changes seen", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text("Observed during current reads in Details. Changes between reads can be missed and their cause is unknown.",
                style = MaterialTheme.typography.bodySmall)
            if (saved != null) {
                Text("Keeps up to 50 saved observations for 30 days. Saving expires after 30 days without a new change.",
                    style = MaterialTheme.typography.bodySmall)
            }
            SelectableDetailText(recordCopy, lines) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (commands?.recording == true)
                TransferChangeCausesList(saved?.changes ?: snapshot.changes, commands.actions, recordCopy)
            if (recordCopy != null && (ownerScope == null || loaded)) {
                val changes = saved?.changes ?: snapshot.changes
                val report = reviewedChangeReport(changes, saved != null, if (saved == null) snapshot.dropped else 0)
                if (report != null) ReviewedTransferChangeReport(report, recordCopy,
                    historyGeneration = saved?.generation) { !writing && prompt == null && history == saved }
            }
            if ((saved?.changes ?: snapshot.changes).isNotEmpty()) {
                CopyDetailValue(recordCopy, "Copy displayed changes", lines.joinToString("\n"))
            }
            if (loaded && authorized()) {
                if (saved == null) {
                    OutlinedButton(onClick = { edit(TransferObservationHistoryStore.Edit.ENABLE, null) },
                        enabled = !writing, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Save future observations")
                    }
                } else {
                    if (saved.changes.isNotEmpty()) {
                        OutlinedButton(onClick = { prompt = HistoryPrompt(TransferObservationHistoryStore.Edit.CLEAR, saved.generation) },
                            enabled = !writing, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("Clear saved observations…")
                        }
                    }
                    OutlinedButton(onClick = { prompt = HistoryPrompt(TransferObservationHistoryStore.Edit.DISABLE, saved.generation) },
                        enabled = !writing, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Stop saving observations…")
                    }
                }
                prompt?.let { reviewed ->
                    val stopping = reviewed.edit == TransferObservationHistoryStore.Edit.DISABLE
                    Text(if (stopping) "Stop saving and erase this transfer's saved observations?"
                        else "Erase this transfer's saved observations and continue saving new ones?")
                    LocalTransferConfirmationActions(
                        confirmLabel = if (stopping) "Stop and clear" else "Clear saved observations",
                        cancelLabel = "Cancel", enabled = !writing,
                        onConfirm = { edit(reviewed.edit, reviewed.generation) }, onCancel = { prompt = null })
                }
            }
            notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}
