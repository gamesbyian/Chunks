package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import io.github.gamesbyian.chunks.l10n.tr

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
    var editing by remember(editor) { mutableStateOf<Pair<DiskCacheField, DiskCacheTarget?>?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    val read = rememberReviewedSettingRead(guard, resetReview = {
        editing = null
    }, load = load)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("native_disk_cache_settings.disk_cache", "{kind} · Disk & cache", kind), style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> tr("native_disk_cache_settings.changing_this_clients_disk_setting", "Changing this client's disk setting…")
            read.loading -> tr("native_disk_cache_settings.reading_this_clients_disk_and_cache_settings",
                "Reading this client's disk and cache settings…")
            read.current != null -> tr("native_disk_cache_settings.disk_and_cache_settings_confirmed_by_this",
                "Disk and cache settings confirmed by this client.")
            else -> tr("native_disk_cache_settings.this_client_reported_no_disk_or_cache",
                "This client reported no disk or cache settings Chunks can confirm.")
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = read.current
        current?.let {
            CopyableClientSettingValues(editor, diskCacheLines(it), tr("native_disk_cache_settings.copy_disk_and_cache_settings",
                "Copy disk and cache settings")) {
                read.current === current && !read.loading && !applying
            }
            Text(DISK_CACHE_MEMORY_NOTE, style = MaterialTheme.typography.bodySmall)
            it.cacheIgnoredReason?.let { reason -> Text(tr("native_disk_cache_settings.they_are_shown_only",
                "{reason}. They are shown only.",
                reason), style = MaterialTheme.typography.bodySmall) }
            it.readOnlyReasons.forEach { (field, reason) ->
                Text(tr("native_disk_cache_settings.it_is_shown_only",
                    "{diskFieldName}: {reason}. It is shown only.",
                    diskFieldName(field).replaceFirstChar(Char::uppercase), reason),
                    style = MaterialTheme.typography.bodySmall)
            }
            restartNote?.let { note -> Text(note, style = MaterialTheme.typography.bodySmall) }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val review = editing
        if (current != null && !read.loading && !applying) {
            if (review == null) {
                NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.DISK)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableDiskSettings.capture(client, current),
                        transferLabel = tr("native_disk_cache_settings.transfer_disk_and_cache_settings",
                            "Transfer disk and cache settings"),
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableDiskSettings.review(client, current, key, value) != null },
                        onReview = { saved ->
                            result = null
                            editing = PortableDiskSettings.review(client, current, saved.key, saved.value)
                        }) { read.current === current && editing == null && !read.loading && !applying }
                }
                if (cacheOwner != null) DiskPresets(current, cacheOwner, kind) { field, target ->
                    result = null
                    editing = field to target
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiskCacheField.entries.filter { ClientDiskCacheEditor.editable(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; editing = candidate to null },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_disk_cache_settings.change",
                                "Change {diskFieldName}",
                                diskFieldName(candidate))) }
                    }
                }
            } else {
                val field = review.first
                DiskCacheEditReview(label, current, field, restartNote, review.second, onCancel = { editing = null }) { target ->
                    guard.start(scope, read.witness, stillReviewed = { editing === review && read.current === current && !read.loading },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            if (cacheOwner != null && field in diskPresetValues &&
                                outcome is SettingEditOutcome.Verified) {
                                CacheHistory.record(cacheOwner, field, current, outcome.observed)
                            }
                            result = diskOutcomeText(diskFieldName(field), outcome)
                            editing = null
                            read.refresh() // Every outcome is followed by a fresh read; nothing is re-sent.
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { read.refresh() }, enabled = !read.loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("native_disk_cache_settings.refresh_disk_and_cache_settings",
                "Refresh disk and cache settings")) }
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
        val name = if (field == DiskCacheField.CACHE_SIZE) tr("native_disk_cache_settings.cache", "cache") else diskFieldName(field)
        Text(tr("native_disk_cache_settings.presets", "{diskFieldName} presets", diskFieldName(field).replaceFirstChar(Char::uppercase)), style = MaterialTheme.typography.titleSmall)
        Text(tr("native_disk_cache_settings.you_can_review_the_previous_value_while",
            "{field} You can review the previous value while the verified setting still matches in this session.",
            when (field) {
            DiskCacheField.FILE_POOL -> tr("native_disk_cache_settings.a_smaller_pool_uses_fewer_file_handles",
                "A smaller pool uses fewer file handles but can require more file reopens.")
            DiskCacheField.CHECKING_MEMORY -> tr("native_disk_cache_settings.more_memory_can_help_check_files_in",
                "More memory can help check files in parallel during a recheck.")
            DiskCacheField.DISK_QUEUE -> tr("native_disk_cache_settings.a_larger_queue_can_absorb_bursts_of",
                "A larger queue can absorb bursts of writes but uses more memory.")
            else -> tr("native_disk_cache_settings.4_mib_limits_memory_use_32_mib",
                "4 MiB limits memory use. 32 MiB lets the client buffer more disk writes.")
        }),
            style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (value in values) {
                if (value != current && value != earlier && supported(value)) {
                    OutlinedButton(onClick = { review(field, target(value)) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        val size = diskValueText(field, value)
                        Text(if (field == DiskCacheField.CACHE_SIZE) tr("native_disk_cache_settings.review_cache",
                            "Review {size} cache",
                            size) else tr("native_disk_cache_settings.review",
                            "Review {name} · {size}",
                            name, size))
                    }
                }
            }
            if (earlier != null) {
                OutlinedButton(onClick = { review(field, target(earlier)) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("native_disk_cache_settings.review_previous",
                        "Review previous {name} · {diskValueText}",
                        name, diskValueText(field, earlier)))
                }
            }
        }
    }
}

internal val DISK_CACHE_MEMORY_NOTE: String get() = tr("native_disk_cache_settings.these_use_the_clients_own_memory_and",
    "These use the client's own memory and files. A larger cache does not make written data safer: bytes count as stored only after " +
    "the client verifies their pieces.")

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
            label = { Text(tr("native_disk_cache_settings.new",
                "New {diskFieldName} ({diskFieldUnit})",
                diskFieldName(field), diskFieldUnit(field))) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        if (requested != null && refusal != null) {
            val bounds = ClientDiskCacheEditor.bounds(field)
            val hint = if (requested.value !in bounds)
                tr("native_disk_cache_settings.enter_to",
                    "Enter {boundsFirst} to {boundsLast} {diskFieldUnit}.",
                    bounds.first / scale, bounds.last / scale, diskFieldUnit(field)) else refusal
            Text(hint, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { target = requested }, enabled = requested != null && refusal == null,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_disk_cache_settings.review_value", "Review value")) }
            if (field == DiskCacheField.CACHE_SIZE && reviewed.autoCacheExpressible)
                OutlinedButton(onClick = { target = DiskCacheTarget.Auto }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("native_disk_cache_settings.review_automatic", "Review automatic"))
                }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    } else {
        val value = diskValueText(field, ClientDiskCacheEditor.wire(chosen))
        Text(tr("native_disk_cache_settings.set_on_to_this_changes_the_client",
            "Set {diskFieldName} on {label} to {value}? This changes the client itself and applies to every transfer on it, not only " +
            "those added with Chunks.{restartNote}",
            diskFieldName(field), label, value, restartNote?.let { " $it" }.orEmpty()))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { if (target === chosen) onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_change",
                "Apply change")) }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}

internal fun diskCacheLines(disk: NativeDiskCache): List<String> =
    DiskCacheField.entries.mapNotNull { field ->
        disk.values[field]?.let { tr("native_disk_cache_settings.read_only_here",
            "{diskFieldTitle} · {diskValueText}{disk, select, yes { (read-only here)} other {}}",
            diskFieldTitle(field), diskValueText(field, it), !ClientDiskCacheEditor.editable(disk, field)) }
    }

internal fun diskValueText(field: DiskCacheField, value: Long): String = when {
    field == DiskCacheField.CACHE_SIZE && value == NativeDiskCache.AUTO -> tr("native_disk_cache_settings.automatic", "automatic")
    field == DiskCacheField.CACHE_SIZE && value == 0L -> tr("common.off_2", "off")
    field == DiskCacheField.PIECE_MEMORY_BYTES ->
        if (value % 1_048_576L == 0L) tr("native_disk_cache_settings.mib", "{value} MiB", value / 1_048_576L) else tr("common.bytes", "{value} bytes", value)
    field.size -> if (value % 1024 == 0L) tr("native_disk_cache_settings.mib", "{value} MiB", value / 1024) else tr("native_disk_cache_settings.kib", "{value} KiB", value)
    field == DiskCacheField.CACHE_EXPIRY -> "$value s"
    else -> value.toString()
}

private fun diskFieldUnit(field: DiskCacheField) = when {
    field == DiskCacheField.DISK_QUEUE -> tr("native_disk_cache_settings.kib_2", "KiB")
    field.size || field == DiskCacheField.PIECE_MEMORY_BYTES -> tr("native_disk_cache_settings.mib_2", "MiB")
    field == DiskCacheField.CACHE_EXPIRY -> tr("common.seconds_2", "seconds")
    field == DiskCacheField.FILE_POOL -> tr("native_disk_cache_settings.files", "files")
    else -> tr("native_disk_cache_settings.threads", "threads")
}

private fun diskFieldTitle(field: DiskCacheField) = when (field) {
    DiskCacheField.CACHE_SIZE -> tr("common.disk_cache", "Disk cache")
    DiskCacheField.CACHE_EXPIRY -> tr("native_disk_cache_settings.disk_cache_expiry", "Disk cache expiry")
    DiskCacheField.PIECE_MEMORY_BYTES -> tr("native_disk_cache_settings.piece_memory_limit", "Piece memory limit")
    DiskCacheField.MEMORY_LIMIT -> tr("native_disk_cache_settings.memory_limit", "Memory limit")
    DiskCacheField.ASYNC_IO_THREADS -> tr("native_disk_cache_settings.disk_i_o_threads", "Disk I/O threads")
    DiskCacheField.HASHING_THREADS -> tr("native_disk_cache_settings.hashing_threads", "Hashing threads")
    DiskCacheField.FILE_POOL -> tr("native_disk_cache_settings.open_files", "Open files")
    DiskCacheField.CHECKING_MEMORY -> tr("native_disk_cache_settings.memory_for_checking_files", "Memory for checking files")
    DiskCacheField.DISK_QUEUE -> tr("native_disk_cache_settings.disk_write_queue", "Disk write queue")
}

internal fun diskFieldName(field: DiskCacheField) = when (field) {
    DiskCacheField.CACHE_SIZE -> tr("native_disk_cache_settings.disk_cache_2", "disk cache")
    DiskCacheField.CACHE_EXPIRY -> tr("native_disk_cache_settings.disk_cache_expiry_2", "disk cache expiry")
    DiskCacheField.PIECE_MEMORY_BYTES -> tr("native_disk_cache_settings.piece_memory_limit_2", "piece memory limit")
    DiskCacheField.MEMORY_LIMIT -> tr("native_disk_cache_settings.memory_limit_2", "memory limit")
    DiskCacheField.ASYNC_IO_THREADS -> tr("native_disk_cache_settings.disk_i_o_threads_2", "disk I/O threads")
    DiskCacheField.HASHING_THREADS -> tr("native_disk_cache_settings.hashing_threads_2", "hashing threads")
    DiskCacheField.FILE_POOL -> tr("native_disk_cache_settings.open_file_limit", "open-file limit")
    DiskCacheField.CHECKING_MEMORY -> tr("native_disk_cache_settings.memory_for_checking_files_2", "memory for checking files")
    DiskCacheField.DISK_QUEUE -> tr("native_disk_cache_settings.disk_write_queue_2", "disk write queue")
}

private fun diskOutcomeText(name: String, outcome: SettingEditOutcome<NativeDiskCache>): String = when (outcome) {
    is SettingEditOutcome.Verified -> tr("common.changed_the_client_now_reports_the_new",
        "Changed: the client now reports the new {name}.",
        name)
    is SettingEditOutcome.Unchanged -> tr("common.no_change_sent_the_client_already_reports",
        "No change sent: the client already reports that {name}.",
        name)
    is SettingEditOutcome.ChangedSinceReview ->
        tr("native_disk_cache_settings.no_change_sent_the_clients_disk_settings",
            "No change sent: the client's disk settings changed since you reviewed them. Check the current values.")
    is SettingEditOutcome.Refused -> tr("common.no_change_sent", "No change sent: {removeSuffix}.", outcome.reason.removeSuffix("."))
    is SettingEditOutcome.Pending ->
        tr("common.the_client_accepted_the_request_but_does",
            "The client accepted the request but does not yet report exactly the new {name}. Check before trying again.",
            name)
    is SettingEditOutcome.Uncertain ->
        tr("common.not_confirmed_the_client_may_have_changed",
            "Not confirmed: the client may have changed the {name}. Check the current values before trying again.",
            name)
}
