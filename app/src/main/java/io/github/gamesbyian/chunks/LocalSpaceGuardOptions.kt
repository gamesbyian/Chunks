package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal object LocalSpaceGuardText {
    const val NOTIFICATION_ID = 4103
    val TITLE: String get() = tr("local_space_guard_options.downloads_paused_storage_low", "Downloads paused: storage low")

    fun size(bytes: Long): String = if (bytes >= LocalSpaceGuardPolicy.GIB)
        String.format(java.util.Locale.ROOT, "%.1f GiB", bytes.toDouble() / LocalSpaceGuardPolicy.GIB)
        else String.format(java.util.Locale.ROOT, "%.0f MiB", bytes.toDouble() / (1024 * 1024))

    fun notice(held: Int, free: Long?, overLimit: Int = 0): String =
        (if (held == 1) tr("local_space_guard_options.1_download_was_paused", "1 download was paused") else tr("local_space_guard_options.downloads_were_paused",
            "{held} downloads were paused",
            held)) +
            (if (overLimit > 0) tr("local_space_guard_options.to_stay_within_your_storage_limits_or",
                " to stay within your storage limits or free-space floor. Completed transfers keep sharing. Free some space or change " +
                "the limit, then resume them in Transfers.")
            else tr("local_space_guard_options.completed_transfers_keep_sharing_free_some_space",
                "{free}. Completed transfers keep sharing. Free some space, then resume them in Transfers.",
                (free?.let { tr("local_space_guard_options.because_only_is_free", " because only {value} is free", size(it)) } ?: tr("local_space_guard_options.because_storage_is_low",
                " because storage is low"))))

    fun status(state: LocalSpaceGuardStore.State): String? {
        val pending = state.unconfirmed
        val confirmed = state.held - pending
        val heldText = if (confirmed > 0) {
            tr("common.chunks_will_not_resume_them_by_itself",
                "{detail}. Chunks will not resume them by itself. Resume each in Transfers when you are ready.",
                (if (confirmed == 1) tr("local_space_guard_options.1_download_is_paused_for_low_storage",
                "1 download is paused for low storage") else tr("local_space_guard_options.downloads_are_paused_for_low_storage",
                "{confirmed} downloads are paused for low storage",
                confirmed)) +
                (state.lastFreeBytes?.let { tr("local_space_guard_options.free_at_last_check", " ({value} free at last check)", size(it)) } ?: ""))
        } else null
        val pendingText = if (pending > 0) {
            if (pending == 1) tr("local_space_guard_options.1_low_storage_pause_request_is_unconfirmed",
                "1 low-storage pause request is unconfirmed. Check Transfers.")
            else tr("local_space_guard_options.low_storage_pause_requests_are_unconfirmed_check",
                "{pending} low-storage pause requests are unconfirmed. Check Transfers.",
                pending)
        } else null
        return listOfNotNull(heldText, pendingText).joinToString(" ").takeIf(String::isNotEmpty)
    }

    fun report(state: LocalSpaceGuardStore.State): String = buildList {
        add(tr("local_space_guard_options.local_low_storage_protection", "Local low-storage protection"))
        add(tr("local_space_guard_options.saved_protection_on",
            "Saved protection · {enabled, select, yes {On} other {Off}}",
            state.settings.enabled))
        if (state.settings.enforceLimits) add(tr("local_space_guard_options.saved_storage_limits_enforced",
            "Saved storage limits · Enforced"))
        add(tr("local_space_guard_options.saved_free_space_floor_bytes",
            "Saved free-space floor · {floorBytes} bytes",
            state.settings.floorBytes))
        add(state.lastFreeBytes?.let { tr("local_space_guard_options.lowest_recorded_free_space_among_checked_locations",
            "Lowest recorded free space among checked locations · {value} bytes",
            it) }
            ?: tr("local_space_guard_options.no_free_space_reading_is_recorded", "No free-space reading is recorded"))
        add(tr("local_space_guard_options.confirmed_low_storage_holds",
            "Confirmed low-storage holds · {held}",
            state.held - state.unconfirmed))
        add(tr("local_space_guard_options.unconfirmed_pause_requests", "Unconfirmed pause requests · {unconfirmed}", state.unconfirmed))
        add(tr("local_space_guard_options.recorded_resume_overrides",
            "Recorded Resume overrides · {marksCount}",
            state.marks.size - state.held))
    }.joinToString("\n")
}

/** Options → Downloads & storage: the opt-in low-storage hold and what it currently holds. */
@Composable
internal fun LocalSpaceGuardOptions(
    storeFactory: (android.content.Context) -> LocalSpaceGuardStore = ::LocalSpaceGuardStore,
    visible: Boolean = true,
    reviewVisible: () -> Boolean = { true }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var store by remember { mutableStateOf<LocalSpaceGuardStore?>(null) }
    var state by remember { mutableStateOf<LocalSpaceGuardStore.State?>(null) }
    var savedLimits by remember { mutableStateOf<Boolean?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var review by remember { mutableStateOf<LocalSpaceGuardStore.State?>(null) }
    var reading by remember { mutableStateOf(false) }
    var writesPending by remember { mutableIntStateOf(0) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        val s = withContext(Dispatchers.IO) { storeFactory(context) }
        store = s
        // The service updates holds on its own lane; reread while this panel is shown.
        while (true) {
            val (observed, limits) = withContext(Dispatchers.IO) {
                val guard = s.read()
                val limits = try { LocalStorageLimits.anySaved(context) } catch (_: Exception) { null }
                guard to limits
            }
            state = observed
            savedLimits = limits
            delay(5_000)
        }
    }
    fun save(next: LocalSpaceGuardPolicy.Settings) {
        val s = store ?: return
        review = null
        writesPending++
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) { s.setSettings(next) }
                state = withContext(Dispatchers.IO) { s.read() }
                notice = if (ok) null else tr("local_space_guard_options.the_storage_setting_could_not_be_saved",
                    "The storage setting could not be saved.")
            } finally {
                writesPending--
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("local_space_guard_options.low_storage", "Low storage"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() })
        val current = state
        val settings = current?.settings ?: LocalSpaceGuardPolicy.Settings()
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = settings.enabled, enabled = current != null, role = Role.Switch,
            onValueChange = { save(settings.copy(enabled = it)) }
        ).testTag("chunks.options.space_guard"), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("common.pause_downloads_when_storage_runs_low", "Pause downloads when storage runs low"), Modifier.weight(1f))
            ChunksSwitch(identity = "space-guard", checked = settings.enabled, onCheckedChange = null)
        }
        Text(tr("local_space_guard_options.while_chunks_is_running_transfers_a_download",
            "While Chunks is running transfers, a download on this device is paused when the storage it saves to has less free space " +
            "than you choose here. Completed transfers keep sharing, and Chunks never resumes a paused download by itself."),
            style = MaterialTheme.typography.bodySmall)
        if (current != null && settings.enabled) {
            val confirmed = buildList {
                add(tr("local_space_guard_options.free_space_floor_b", "Free-space floor · {floorBytes} B", settings.floorBytes))
                if (current.held > 0) current.lastFreeBytes?.let { add(tr("local_space_guard_options.free_at_last_check_b",
                    "Free at last check · {value} B",
                    it)) }
            }
            CopyableClientSettingValues(
                owner = current, displayed = listOf(tr("local_space_guard_options.keep_free",
                    "Keep {floorBytes} free",
                    LocalSpaceGuardText.size(settings.floorBytes))),
                complete = confirmed, copyLabel = tr("local_space_guard_options.copy_saved_storage_limit", "Copy saved storage limit"),
                current = { state == current && writesPending == 0 }
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LocalSpaceGuardPolicy.FLOORS.forEach { floor ->
                    FilterChip(selected = settings.floorBytes == floor, onClick = { save(settings.copy(floorBytes = floor)) },
                        label = { Text(LocalSpaceGuardText.size(floor)) }, modifier = Modifier.heightIn(min = 48.dp))
                }
            }
        }
        LocalStorageLimitSwitch(settings, current != null, savedLimits) { save(settings.copy(enforceLimits = it)) }
        current?.let(LocalSpaceGuardText::status)?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Yellow,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("chunks.options.space_guard.status"))
        }
        val snapshot = review
        val stillAuthorized = {
            snapshot != null && review === snapshot && state?.settings == snapshot.settings && reviewVisible()
        }
        val open = stillAuthorized()
        BackHandler(open) { review = null }
        LaunchedEffect(snapshot, open) { if (!open && review === snapshot) review = null }
        if (snapshot != null && open) {
            val report = LocalSpaceGuardText.report(snapshot)
            val clipboard = rememberInformationClipboard(report, sensitive = true, authorized = stillAuthorized)
            SelectableInformation(clipboard) { Text(report) }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = {
                    val journal = store ?: return@OutlinedButton
                    if (reading || !stillAuthorized()) return@OutlinedButton
                    reading = true
                    scope.launch {
                        try {
                            val saved = withContext(Dispatchers.IO) { journal.read() }
                            if (saved.settings != snapshot.settings) review = null
                            if (stillAuthorized()) clipboard.copy(report)
                        } finally {
                            reading = false
                        }
                    }
                }, enabled = !reading, modifier = place) { Text(tr("local_space_guard_options.copy_recorded_storage_report",
                    "Copy recorded storage report")) }
                OutlinedButton(onClick = { review = null }, modifier = place) {
                    Text(tr("local_space_guard_options.done_reviewing_storage", "Done reviewing storage"))
                }
            }
        } else if (current != null && reviewVisible()) {
            OutlinedButton(onClick = {
                val journal = store ?: return@OutlinedButton
                if (reading || !reviewVisible()) return@OutlinedButton
                reading = true
                scope.launch {
                    try {
                        val saved = withContext(Dispatchers.IO) { journal.read() }
                        if (reviewVisible() && saved.settings == state?.settings) review = saved
                    } finally {
                        reading = false
                    }
                }
            }, enabled = !reading, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("local_space_guard_options.review_low_storage_report", "Review low-storage report"))
            }
        }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** Enforcement of the limits saved in Storage; without one there is nothing to enforce. */
@Composable
private fun LocalStorageLimitSwitch(
    settings: LocalSpaceGuardPolicy.Settings, ready: Boolean, saved: Boolean?, change: (Boolean) -> Unit
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = settings.enforceLimits, enabled = ready, role = Role.Switch, onValueChange = change
    ).testTag("chunks.options.storage_limits"), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("common.pause_downloads_that_would_pass_my_storage", "Pause downloads that would pass my storage limits"), Modifier.weight(1f))
        ChunksSwitch(identity = "storage-limits", checked = settings.enforceLimits, onCheckedChange = null)
    }
    Text(tr("local_space_guard_options.uses_the_folder_and_combined_volume_limits",
        "Uses the folder and combined volume limits saved in Storage. A download on this device is paused when the space it still " +
        "needs would pass a limit. Downloads already running keep their room first, and one you resume stays running. Nothing is " +
        "deleted. The estimate can lag behind other writes to the same storage."),
        style = MaterialTheme.typography.bodySmall)
    if (settings.enforceLimits && saved == false) Text(tr("local_space_guard_options.no_storage_limit_is_saved_so_nothing",
        "No storage limit is saved, so nothing is paused for one."),
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow)
}
