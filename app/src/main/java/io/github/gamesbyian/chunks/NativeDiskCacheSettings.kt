package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientDiskCacheEditor
import io.github.gamesbyian.chunks.rpc.DiskCacheField
import io.github.gamesbyian.chunks.rpc.DiskCacheTarget
import io.github.gamesbyian.chunks.rpc.NativeDiskCache
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * F04.21 / O070: the client's own disk, cache and file settings. Only fields the client reports are
 * shown; each change is one reviewed field through [ClientDiskCacheEditor] with fresh readback.
 */
@Composable
internal fun NativeDiskCacheSettings(
    label: String, kind: String, editor: ClientDiskCacheEditor, restartNote: String? = null,
    /** The caller's exact-client authority (selected profile, account), re-checked up to the wire. */
    ownerCurrent: () -> Boolean = { true },
    load: suspend () -> NativeDiskCache?
) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var disk by remember(editor) { mutableStateOf<NativeDiskCache?>(null) }
    var editing by remember(editor) { mutableStateOf<DiskCacheField?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    // A plain flag, not Compose state: two activations of the same confirmation before
    // recomposition must not both start the workflow, which permits one write per invocation.
    val inFlight = remember(editor) { AtomicBoolean(false) }
    val shown = remember(editor) { AtomicBoolean(true) }
    DisposableEffect(editor) { onDispose { shown.set(false) } }
    LaunchedEffect(editor, refresh) {
        loading = true
        disk = null
        try {
            disk = withTimeoutOrNull(45_000) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            disk = null
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$kind · Disk & cache", style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> "Changing this client's disk setting…"
            loading -> "Reading this client's disk and cache settings…"
            disk != null -> "Disk and cache settings confirmed by this client."
            else -> "This client reported no disk or cache settings Chunks can confirm."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = disk
        current?.let {
            CopyableClientSettingValues(editor, diskCacheLines(it), "Copy disk and cache settings") {
                disk === current && !loading && !applying
            }
            Text(DISK_CACHE_MEMORY_NOTE, style = MaterialTheme.typography.bodySmall)
            it.cacheIgnoredReason?.let { reason -> Text("$reason. They are shown only.", style = MaterialTheme.typography.bodySmall) }
            it.readOnlyReasons.forEach { (field, reason) ->
                Text("${diskFieldName(field).replaceFirstChar(Char::uppercase)}: $reason. It is shown only.",
                    style = MaterialTheme.typography.bodySmall)
            }
            restartNote?.let { note -> Text(note, style = MaterialTheme.typography.bodySmall) }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        if (current != null && !loading && !applying) {
            if (field == null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiskCacheField.entries.filter { ClientDiskCacheEditor.editable(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${diskFieldName(candidate)}") }
                    }
                }
            } else {
                DiskCacheEditReview(label, current, field, restartNote, onCancel = { editing = null }) { target ->
                    if (!inFlight.compareAndSet(false, true)) return@DiskCacheEditReview
                    if (editing != field || disk !== current) {
                        inFlight.set(false)
                        return@DiskCacheEditReview
                    }
                    applying = true
                    // Authority captured at confirmation: the selected client, saved credentials, privacy
                    // policy and lifecycle must all be unchanged at every check up to the wire write.
                    val credentialEpoch = RemoteCredentialLock.capture()
                    val policyEpoch = TransferPrivacyPolicyStore.revision
                    val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
                    val authority = {
                        shown.get() && ownerCurrent() && RemoteCredentialLock.current(credentialEpoch) &&
                            policyEpoch == TransferPrivacyPolicyStore.revision &&
                            lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision
                    }
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val outcome = try {
                                withContext(RemoteWriteOwnerFence(authority)) { editor.apply(current, field, target) }
                            } catch (cancel: CancellationException) {
                                // The fence refuses before dispatch; only a cancelled section propagates.
                                if (!currentCoroutineContext().isActive) throw cancel
                                SettingEditOutcome.Refused("The selected connection changed; nothing was written")
                            } catch (_: Exception) {
                                SettingEditOutcome.Uncertain("The client's reply was lost; refresh before trying again")
                            }
                            result = diskOutcomeText(diskFieldName(field), outcome)
                            editing = null
                            refresh++ // Every outcome is followed by a fresh read; nothing is re-sent.
                        } finally {
                            applying = false
                            inFlight.set(false)
                        }
                    }
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh disk and cache settings") }
    }
}

internal const val DISK_CACHE_MEMORY_NOTE = "These use the client's own memory and files. A larger cache does not " +
    "make written data safer: bytes count as stored only after the client verifies their pieces."

@Composable
private fun DiskCacheEditReview(
    label: String, reviewed: NativeDiskCache, field: DiskCacheField, restartNote: String?,
    onCancel: () -> Unit, onApply: (DiskCacheTarget) -> Unit
) {
    var draft by remember(field) { mutableStateOf("") }
    var target by remember(field) { mutableStateOf<DiskCacheTarget?>(null) }
    val chosen = target
    if (chosen == null) {
        val entered = draft.toLongOrNull()
        val requested = entered?.let { if (field.size) DiskCacheTarget.Value(it * 1024) else DiskCacheTarget.Value(it) }
        val refusal = requested?.let { ClientDiskCacheEditor.representable(reviewed, field, it) }
        OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(9) },
            label = { Text("New ${diskFieldName(field)} (${diskFieldUnit(field)})") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        if (requested != null && refusal != null) Text(refusal, style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { target = requested }, enabled = requested != null && refusal == null,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Review value") }
            if (field == DiskCacheField.CACHE_SIZE && reviewed.autoCacheExpressible)
                OutlinedButton(onClick = { target = DiskCacheTarget.Auto }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Review automatic")
                }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    } else {
        val value = diskValueText(field, ClientDiskCacheEditor.wire(chosen))
        Text("Set ${diskFieldName(field)} on $label to $value? This changes the client itself and applies to every " +
            "transfer on it, not only those added with Chunks." + restartNote?.let { " $it" }.orEmpty())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

internal fun diskCacheLines(disk: NativeDiskCache): List<String> =
    DiskCacheField.entries.mapNotNull { field ->
        disk.values[field]?.let { "${diskFieldTitle(field)} · ${diskValueText(field, it)}" +
            if (!ClientDiskCacheEditor.editable(disk, field)) " (read-only here)" else "" }
    }

internal fun diskValueText(field: DiskCacheField, value: Long): String = when {
    field == DiskCacheField.CACHE_SIZE && value == NativeDiskCache.AUTO -> "automatic"
    field == DiskCacheField.CACHE_SIZE && value == 0L -> "off"
    field.size -> if (value % 1024 == 0L) "${value / 1024} MiB" else "$value KiB"
    field == DiskCacheField.CACHE_EXPIRY -> "$value s"
    else -> value.toString()
}

private fun diskFieldUnit(field: DiskCacheField) = when {
    field.size -> "MiB"
    field == DiskCacheField.CACHE_EXPIRY -> "seconds"
    field == DiskCacheField.FILE_POOL -> "files"
    else -> "threads"
}

private fun diskFieldTitle(field: DiskCacheField) = when (field) {
    DiskCacheField.CACHE_SIZE -> "Disk cache"
    DiskCacheField.CACHE_EXPIRY -> "Disk cache expiry"
    DiskCacheField.MEMORY_LIMIT -> "Memory limit"
    DiskCacheField.ASYNC_IO_THREADS -> "Disk I/O threads"
    DiskCacheField.HASHING_THREADS -> "Hashing threads"
    DiskCacheField.FILE_POOL -> "Open files"
}

private fun diskFieldName(field: DiskCacheField) = when (field) {
    DiskCacheField.CACHE_SIZE -> "disk cache"
    DiskCacheField.CACHE_EXPIRY -> "disk cache expiry"
    DiskCacheField.MEMORY_LIMIT -> "memory limit"
    DiskCacheField.ASYNC_IO_THREADS -> "disk I/O threads"
    DiskCacheField.HASHING_THREADS -> "hashing threads"
    DiskCacheField.FILE_POOL -> "open-file limit"
}

private fun diskOutcomeText(name: String, outcome: SettingEditOutcome<NativeDiskCache>): String = when (outcome) {
    is SettingEditOutcome.Verified -> "Changed: the client now reports the new $name."
    is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that $name."
    is SettingEditOutcome.ChangedSinceReview ->
        "No change sent: the client's disk settings changed since you reviewed them. Check the current values."
    is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
    is SettingEditOutcome.Pending ->
        "The client accepted the request but does not yet report exactly the new $name. Check before trying again."
    is SettingEditOutcome.Uncertain ->
        "Not confirmed: the client may have changed the $name. Check the current values before trying again."
}
