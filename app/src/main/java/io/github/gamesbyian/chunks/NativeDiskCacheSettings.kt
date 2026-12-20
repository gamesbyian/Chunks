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
import io.github.gamesbyian.chunks.rpc.ClientDiskCacheEditor
import io.github.gamesbyian.chunks.rpc.DiskCacheField
import io.github.gamesbyian.chunks.rpc.DiskCacheTarget
import io.github.gamesbyian.chunks.rpc.NativeDiskCache
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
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
    cacheOwner: String? = null,
    load: suspend () -> NativeDiskCache?
) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var disk by remember(editor) { mutableStateOf<NativeDiskCache?>(null) }
    var editing by remember(editor) { mutableStateOf<Pair<DiskCacheField, DiskCacheTarget?>?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    // The authority this reading was taken under; Apply needs both to be current.
    var reviewedAuthority by remember(editor) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    LaunchedEffect(editor, refresh) {
        loading = true
        disk = null
        editing = null
        reviewedAuthority = null
        try {
            val witness = guard.capture()
            disk = withTimeoutOrNull(45_000) { load() }
            reviewedAuthority = witness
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
            disk != null && reviewedAuthority?.current() == true -> "Disk and cache settings confirmed by this client."
            else -> "This client reported no disk or cache settings Chunks can confirm."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = disk?.takeIf { reviewedAuthority?.current() == true }
        current?.let {
            CopyableClientSettingValues(editor, diskCacheLines(it), "Copy disk and cache settings") {
                reviewedAuthority?.current() == true && disk === current && !loading && !applying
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
        val review = editing
        if (current != null && !loading && !applying) {
            if (review == null) {
                PortableDiskSettings.client(kind)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableDiskSettings.capture(client, current),
                        transferLabel = "Transfer disk and cache settings",
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableDiskSettings.review(client, current, key, value) != null },
                        onReview = { saved ->
                            result = null
                            editing = PortableDiskSettings.review(client, current, saved.key, saved.value)
                        }) { reviewedAuthority?.current() == true && disk === current && editing == null && !loading && !applying }
                }
                if (cacheOwner != null) DiskPresets(current, cacheOwner, kind) { field, target ->
                    result = null
                    editing = field to target
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiskCacheField.entries.filter { ClientDiskCacheEditor.editable(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; editing = candidate to null },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${diskFieldName(candidate)}") }
                    }
                }
            } else {
                val field = review.first
                DiskCacheEditReview(label, current, field, restartNote, review.second, onCancel = { editing = null }) { target ->
                    guard.start(scope, reviewedAuthority, stillReviewed = { editing === review && disk === current && !loading },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            if (cacheOwner != null && field in diskPresetValues &&
                                outcome is SettingEditOutcome.Verified) {
                                CacheHistory.record(cacheOwner, field, current, outcome.observed)
                            }
                            result = diskOutcomeText(diskFieldName(field), outcome)
                            editing = null
                            refresh++ // Every outcome is followed by a fresh read; nothing is re-sent.
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh disk and cache settings") }
    }
}

private val diskPresetValues = mapOf(
    DiskCacheField.CACHE_SIZE to listOf(4096L, 32768L),
    DiskCacheField.FILE_POOL to listOf(40L, 100L),
    DiskCacheField.CHECKING_MEMORY to listOf(16384L, 65536L),
    DiskCacheField.DISK_QUEUE to listOf(512L, 2048L)
)

/** Only confirmed values, never an editor, credential or authority. Process memory only. */
private object CacheHistory {
    private val changes = LinkedHashMap<Pair<String, DiskCacheField>, Pair<Long, Long>>()

    fun record(owner: String, field: DiskCacheField, before: NativeDiskCache, after: NativeDiskCache) {
        val old = before.values[field] ?: return
        val new = after.values[field] ?: return
        val key = owner to field
        changes.remove(key)
        if (old != new) changes[key] = old to new
        if (changes.size > 128) changes.remove(changes.keys.first())
    }

    fun earlier(owner: String, field: DiskCacheField, current: Long) =
        changes[owner to field]?.takeIf { it.second == current }?.first
}

@Composable
private fun DiskPresets(disk: NativeDiskCache, owner: String, kind: String,
    review: (DiskCacheField, DiskCacheTarget) -> Unit) {
    for ((field, values) in diskPresetValues) {
        if (field != DiskCacheField.CACHE_SIZE && kind != "qBittorrent") continue
        val current = disk.values[field] ?: continue
        fun target(value: Long) = if (field == DiskCacheField.CACHE_SIZE && value == NativeDiskCache.AUTO)
            DiskCacheTarget.Auto else DiskCacheTarget.Value(value)
        fun supported(value: Long) = ClientDiskCacheEditor.representable(disk, field, target(value)) == null
        if (!supported(current)) continue
        val earlier = CacheHistory.earlier(owner, field, current)?.takeIf(::supported)
        val name = if (field == DiskCacheField.CACHE_SIZE) "cache" else diskFieldName(field)
        Text(diskFieldName(field).replaceFirstChar(Char::uppercase) + " presets", style = MaterialTheme.typography.titleSmall)
        Text(when (field) {
            DiskCacheField.FILE_POOL -> "A smaller pool uses fewer file handles but can require more file reopens."
            DiskCacheField.CHECKING_MEMORY -> "More memory can help check files in parallel during a recheck."
            DiskCacheField.DISK_QUEUE -> "A larger queue can absorb bursts of writes but uses more memory."
            else -> "4 MiB limits memory use. 32 MiB lets the client buffer more disk writes."
        } + " You can review the previous value while the verified setting still matches in this session.",
            style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (value in values) {
                if (value != current && value != earlier && supported(value)) {
                    OutlinedButton(onClick = { review(field, target(value)) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        val size = diskValueText(field, value)
                        Text(if (field == DiskCacheField.CACHE_SIZE) "Review $size cache" else "Review $name · $size")
                    }
                }
            }
            if (earlier != null) {
                OutlinedButton(onClick = { review(field, target(earlier)) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Review previous $name · ${diskValueText(field, earlier)}")
                }
            }
        }
    }
}

internal const val DISK_CACHE_MEMORY_NOTE = "These use the client's own memory and files. A larger cache does not " +
    "make written data safer: bytes count as stored only after the client verifies their pieces."

@Composable
private fun DiskCacheEditReview(
    label: String, reviewed: NativeDiskCache, field: DiskCacheField, restartNote: String?,
    initial: DiskCacheTarget?, onCancel: () -> Unit, onApply: (DiskCacheTarget) -> Unit
) {
    var draft by remember(field) { mutableStateOf("") }
    var target by remember(field, initial) { mutableStateOf(initial) }
    val chosen = target
    if (chosen == null) {
        val entered = draft.toLongOrNull()
        val scale = when {
            field == DiskCacheField.PIECE_MEMORY_BYTES -> 1_048_576L
            field.size && field != DiskCacheField.DISK_QUEUE -> 1024L
            else -> 1L
        }
        val requested = entered?.let { DiskCacheTarget.Value(it * scale) }
        val refusal = requested?.let { ClientDiskCacheEditor.representable(reviewed, field, it) }
        OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(9) },
            label = { Text("New ${diskFieldName(field)} (${diskFieldUnit(field)})") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        if (requested != null && refusal != null) {
            val bounds = ClientDiskCacheEditor.bounds(field)
            val hint = if (requested.value !in bounds)
                "Enter ${bounds.first / scale} to ${bounds.last / scale} ${diskFieldUnit(field)}." else refusal
            Text(hint, style = MaterialTheme.typography.bodySmall)
        }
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
            Button(onClick = { if (target === chosen) onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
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
    field == DiskCacheField.PIECE_MEMORY_BYTES ->
        if (value % 1_048_576L == 0L) "${value / 1_048_576L} MiB" else "$value bytes"
    field.size -> if (value % 1024 == 0L) "${value / 1024} MiB" else "$value KiB"
    field == DiskCacheField.CACHE_EXPIRY -> "$value s"
    else -> value.toString()
}

private fun diskFieldUnit(field: DiskCacheField) = when {
    field == DiskCacheField.DISK_QUEUE -> "KiB"
    field.size || field == DiskCacheField.PIECE_MEMORY_BYTES -> "MiB"
    field == DiskCacheField.CACHE_EXPIRY -> "seconds"
    field == DiskCacheField.FILE_POOL -> "files"
    else -> "threads"
}

private fun diskFieldTitle(field: DiskCacheField) = when (field) {
    DiskCacheField.CACHE_SIZE -> "Disk cache"
    DiskCacheField.CACHE_EXPIRY -> "Disk cache expiry"
    DiskCacheField.PIECE_MEMORY_BYTES -> "Piece memory limit"
    DiskCacheField.MEMORY_LIMIT -> "Memory limit"
    DiskCacheField.ASYNC_IO_THREADS -> "Disk I/O threads"
    DiskCacheField.HASHING_THREADS -> "Hashing threads"
    DiskCacheField.FILE_POOL -> "Open files"
    DiskCacheField.CHECKING_MEMORY -> "Memory for checking files"
    DiskCacheField.DISK_QUEUE -> "Disk write queue"
}

internal fun diskFieldName(field: DiskCacheField) = when (field) {
    DiskCacheField.CACHE_SIZE -> "disk cache"
    DiskCacheField.CACHE_EXPIRY -> "disk cache expiry"
    DiskCacheField.PIECE_MEMORY_BYTES -> "piece memory limit"
    DiskCacheField.MEMORY_LIMIT -> "memory limit"
    DiskCacheField.ASYNC_IO_THREADS -> "disk I/O threads"
    DiskCacheField.HASHING_THREADS -> "hashing threads"
    DiskCacheField.FILE_POOL -> "open-file limit"
    DiskCacheField.CHECKING_MEMORY -> "memory for checking files"
    DiskCacheField.DISK_QUEUE -> "disk write queue"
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
