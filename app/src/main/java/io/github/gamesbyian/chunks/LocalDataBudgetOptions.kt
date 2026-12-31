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
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal object LocalDataBudgetText {
    const val NOTIFICATION_ID = 4104
    val TITLE: String get() = tr("local_data_budget_options.transfers_paused_data_limit_reached", "Transfers paused: data limit reached")

    fun size(bytes: Long): String = if (bytes >= LocalDataBudgetPolicy.GIB)
        String.format(java.util.Locale.ROOT, "%.1f GiB", bytes.toDouble() / LocalDataBudgetPolicy.GIB)
        else String.format(java.util.Locale.ROOT, "%.0f MiB", bytes.toDouble() / (1024 * 1024))

    private fun date(millis: Long, zone: ZoneId) =
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(Instant.ofEpochMilli(millis).atZone(zone))

    fun notice(held: Int, used: Long?, limit: Long): String =
        tr("local_data_budget_options.because_counted_this_period_reached_your_limit",
            "{detail} because {used} counted this period reached your {limit} limit. Chunks will not resume them by itself, not even " +
            "when the period resets.",
            (if (held == 1) tr("local_data_budget_options.1_transfer_on_this_device_was_paused", "1 transfer on this device was paused") else tr("local_data_budget_options.transfers_on_this_device_were_paused",
            "{held} transfers on this device were paused",
            held)), used?.let(::size) ?: tr("local_data_budget_options.the_data", "the data"), size(limit))

    fun usage(state: LocalDataBudgetStore.State, zone: ZoneId = ZoneId.systemDefault()): String? {
        if (!state.settings.enabled) return null
        val u = state.usage ?: return tr("local_data_budget_options.counting_starts_with_the_next_status_check",
            "Counting starts with the next status check while transfers run.")
        val next = LocalDataBudgetPolicy.nextReset(u.periodStartMillis, zone)
        return tr("local_data_budget_options.used_of_resets",
            "Used {usedBytes} of {limitBytes}{detail}. Resets {date}.",
            size(u.usedBytes), size(state.settings.limitBytes), (if (u.countingSinceMillis > u.periodStartMillis) tr("local_data_budget_options.since_counting_began_on",
                " since counting began on {date}",
                date(u.countingSinceMillis, zone))
                else tr("local_data_budget_options.since", " since {date}", date(u.periodStartMillis, zone))), date(next, zone))
    }

    fun approachingLimit(state: LocalDataBudgetStore.State, now: Long, zone: ZoneId): Boolean {
        val settings = state.settings
        val sample = state.usage ?: return false
        val observedAt = sample.lastObservedMillis ?: return false
        val limit = settings.limitBytes
        val currentPeriod = LocalDataBudgetPolicy.periodStart(now, settings.resetDay, zone)
        return settings.enabled && sample.periodStartMillis == currentPeriod && observedAt in currentPeriod..now &&
            sample.usedBytes >= limit - limit / 5 && sample.usedBytes < limit
    }

    fun status(state: LocalDataBudgetStore.State): String? {
        val pending = state.unconfirmed
        val confirmed = state.held - pending
        val heldText = if (confirmed > 0) {
            tr("common.chunks_will_not_resume_them_by_itself",
                "{detail}. Chunks will not resume them by itself. Resume each in Transfers when you are ready.",
                (if (confirmed == 1) tr("local_data_budget_options.1_transfer_is_paused_for_the_data",
                "1 transfer is paused for the data limit") else tr("local_data_budget_options.transfers_are_paused_for_the_data_limit",
                "{confirmed} transfers are paused for the data limit",
                confirmed)))
        } else null
        val pendingText = if (pending > 0) {
            if (pending == 1) tr("local_data_budget_options.1_data_limit_pause_request_is_unconfirmed",
                "1 data-limit pause request is unconfirmed. Check Transfers.")
            else tr("local_data_budget_options.data_limit_pause_requests_are_unconfirmed_check",
                "{pending} data-limit pause requests are unconfirmed. Check Transfers.",
                pending)
        } else null
        return listOfNotNull(heldText, pendingText).joinToString(" ").takeIf(String::isNotEmpty)
    }

    fun exactUsage(state: LocalDataBudgetStore.State, zone: ZoneId): String? {
        val settings = state.settings
        val usage = state.usage ?: return null
        val sampled = usage.lastObservedMillis ?: return null
        if (!settings.enabled) return null
        return buildList {
            add(tr("local_data_budget_options.local_monthly_data_usage", "Local monthly data usage"))
            if (usage.incomplete) add(tr("local_data_budget_options.incomplete_period_some_payload_readings_were_unavailable",
                "Incomplete period · some payload readings were unavailable"))
            add(tr("local_data_budget_options.recorded_payload_bytes", "Recorded payload · {usedBytes} bytes", usage.usedBytes))
            add(tr("local_data_budget_options.monthly_limit_bytes", "Monthly limit · {limitBytes} bytes", settings.limitBytes))
            add(tr("local_data_budget_options.scope_android_metered_and_unknown_metering_readings",
                "Scope · {meteredOnly, select, yes {Android metered and unknown-metering readings} other {All networks}}",
                settings.meteredOnly))
            add(tr("local_data_budget_options.counting_began",
                "Counting began · {countingSinceMillis}",
                Instant.ofEpochMilli(usage.countingSinceMillis)))
            add(tr("local_data_budget_options.last_reading", "Last reading · {sampled}", Instant.ofEpochMilli(sampled)))
            if (approachingLimit(state, sampled, zone)) add(tr("local_data_budget_options.recorded_usage_was_at_least_80_of",
                "Recorded usage was at least 80% of the data limit."))
            if (LocalDataBudgetPolicy.periodStart(sampled, settings.resetDay, zone) == usage.periodStartMillis) {
                val reset = Instant.ofEpochMilli(LocalDataBudgetPolicy.nextReset(usage.periodStartMillis, zone))
                add(tr("local_data_budget_options.next_reset",
                    "Next reset · {toOffsetDateTime} ({id})",
                    reset.atZone(zone).toOffsetDateTime(), zone.id))
            }
        }.joinToString("\n")
    }
}

/** Options → Downloads & storage: the opt-in monthly data limit for This device. */
@Composable
internal fun LocalDataBudgetOptions(
    storeFactory: (android.content.Context) -> LocalDataBudgetStore = ::LocalDataBudgetStore,
    visible: Boolean = true,
    reviewVisible: () -> Boolean = { true }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var store by remember { mutableStateOf<LocalDataBudgetStore?>(null) }
    var state by remember { mutableStateOf<LocalDataBudgetStore.State?>(null) }
    var reportClock by remember { mutableStateOf(System.currentTimeMillis()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var review by remember { mutableStateOf<Pair<LocalDataBudgetStore.State, ZoneId>?>(null) }
    var copying by remember { mutableStateOf(false) }
    var writesPending by remember { mutableIntStateOf(0) }
    // One lock for the periodic reread and every save: a reread that began before a save can never replace the
    // saved state afterwards, and each save changes the freshly stored settings, never a stale copy of them.
    val lock = remember { Mutex() }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        val s = withContext(Dispatchers.IO) { storeFactory(context) }
        store = s
        // The service counts on its own lane; reread while this panel is shown.
        while (true) {
            lock.withLock {
                state = withContext(Dispatchers.IO) { s.read() }
                reportClock = System.currentTimeMillis()
            }
            delay(5_000)
        }
    }
    fun save(change: (LocalDataBudgetPolicy.Settings) -> LocalDataBudgetPolicy.Settings) {
        val s = store ?: return
        writesPending++
        scope.launch {
            try {
                lock.withLock {
                    val (ok, updated) = withContext(Dispatchers.IO) { s.updateSettings(change) to s.read() }
                    state = updated
                    notice = if (ok) null else tr("local_data_budget_options.the_data_limit_setting_could_not_be",
                        "The data limit setting could not be saved.")
                }
            } finally {
                writesPending--
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("local_data_budget_options.data_limit", "Data limit"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() })
        val current = state
        val settings = current?.settings ?: LocalDataBudgetPolicy.Settings()
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = settings.enabled, enabled = current != null, role = Role.Switch,
            onValueChange = { on -> save { it.copy(enabled = on) } }
        ).testTag(TAG), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("common.pause_transfers_at_a_monthly_data_limit", "Pause transfers at a monthly data limit"), Modifier.weight(1f))
            ChunksSwitch(identity = "monthly-limit", checked = settings.enabled, onCheckedChange = null)
        }
        Text(tr("local_data_budget_options.chunks_counts_the_torrent_data_that_transfers",
            "Chunks counts the torrent data that transfers on this device download and upload, while it runs them. Network overhead " +
            "and other apps are not included, so your carrier may count more. When the limit is reached, running transfers are paused " +
            "once. Chunks never resumes them by itself, even after the monthly reset. Turning this on starts a new count."),
            style = MaterialTheme.typography.bodySmall)
        if (current != null && settings.enabled) {
            if (current.usage?.incomplete == true)
                Text(tr("local_data_budget_options.some_payload_readings_were_unavailable_this_periods",
                    "Some payload readings were unavailable. This period’s total may be low. Counting resumes from the next valid " +
                    "reading."))
            Text(tr("local_data_budget_options.download_and_upload_counters_reset_separately_a",
                "Download and upload counters reset separately. A lower counter contributes its new value. Readings can lag behind " +
                "traffic."))
            val networkLabel = if (settings.meteredOnly) tr("common.mobile_and_other_metered_data", "Mobile and other metered data") else tr("common.all_networks", "All networks")
            val confirmed = buildList {
                add(tr("local_data_budget_options.monthly_data_limit_b", "Monthly data limit · {limitBytes} B", settings.limitBytes))
                add(networkLabel)
                add(tr("local_data_budget_options.resets_on_day_of_each_month", "Resets on day {resetDay} of each month", settings.resetDay))
                current.usage?.let { add(tr("local_data_budget_options.counted_payload_b", "Counted payload · {usedBytes} B", it.usedBytes)) }
            }
            CopyableClientSettingValues(
                owner = current, displayed = listOf(tr("local_data_budget_options.monthly_limit",
                    "Monthly limit · {limitBytes}",
                    LocalDataBudgetText.size(settings.limitBytes))),
                complete = confirmed, copyLabel = tr("local_data_budget_options.copy_saved_data_limit", "Copy saved data limit"),
                current = { state == current && writesPending == 0 }
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LocalDataBudgetPolicy.LIMITS.forEach { limit ->
                    FilterChip(selected = settings.limitBytes == limit, onClick = { save { it.copy(limitBytes = limit) } },
                        label = { Text(LocalDataBudgetText.size(limit)) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.limit"))
                }
            }
            Text(tr("local_data_budget_options.count", "Count:"), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = settings.meteredOnly, onClick = { save { it.copy(meteredOnly = true) } },
                    label = { Text(tr("common.mobile_and_other_metered_data", "Mobile and other metered data")) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.metered"))
                FilterChip(selected = !settings.meteredOnly, onClick = { save { it.copy(meteredOnly = false) } },
                    label = { Text(tr("common.all_networks", "All networks")) }, modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.all"))
            }
            if (settings.meteredOnly) Text(tr("local_data_budget_options.chunks_uses_androids_network_classification_at_each",
                "Chunks uses Android's network classification at each payload reading. Readings with unknown metering count toward " +
                "the limit. Transfers are paused only on a confirmed metered network."),
                style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { save { it.copy(resetDay = (it.resetDay - 1).coerceAtLeast(1)) } },
                    enabled = settings.resetDay > 1, modifier = Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = tr("local_data_budget_options.earlier_reset_day", "Earlier reset day") }) { Text("−") }
                Text(tr("local_data_budget_options.resets_on_day_of_each_month",
                    "Resets on day {resetDay} of each month",
                    settings.resetDay), Modifier.weight(1f).testTag("$TAG.reset_day"),
                    style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { save { it.copy(resetDay = (it.resetDay + 1).coerceAtMost(28)) } },
                    enabled = settings.resetDay < 28, modifier = Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = tr("local_data_budget_options.later_reset_day", "Later reset day") }) { Text("+") }
            }
        }
        current?.let { LocalDataBudgetText.usage(it) }?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$TAG.usage"))
        }
        if (current != null && LocalDataBudgetText.approachingLimit(current, reportClock, ZoneId.systemDefault())) {
            Text(tr("local_data_budget_options.recorded_usage_for_this_period_is_at",
                "Recorded usage for this period is at least 80% of the data limit."),
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        current?.let(LocalDataBudgetText::status)?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Yellow,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.status"))
        }
        val checked = review
        val source = checked?.first
        val zone = checked?.second
        val report = if (source != null && zone != null) LocalDataBudgetText.exactUsage(source, zone) else null
        val reportCurrent = {
            reviewVisible() && review === checked && settings.enabled && state?.settings == source?.settings &&
                state?.settingsRevision == source?.settingsRevision &&
                state?.usage?.periodStartMillis == source?.usage?.periodStartMillis && ZoneId.systemDefault() == zone
        }
        val open = report != null && reportCurrent()
        BackHandler(open) { review = null }
        LaunchedEffect(checked, open) { if (!open && review === checked) review = null }
        if (report != null && open) {
            val clipboard = rememberInformationClipboard(report, sensitive = true, authorized = reportCurrent)
            SelectableInformation(clipboard) { Text(report) }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = {
                    val journal = store ?: return@OutlinedButton
                    if (copying || !reportCurrent()) return@OutlinedButton
                    copying = true
                    scope.launch {
                        try {
                            lock.withLock {
                                val observed = withContext(Dispatchers.IO) { journal.read() }
                                state = observed
                                if (reportCurrent()) clipboard.copy(report)
                            }
                        } finally {
                            copying = false
                        }
                    }
                }, enabled = !copying, modifier = place) { Text(tr("local_data_budget_options.copy_recorded_data_usage",
                    "Copy recorded data usage")) }
                OutlinedButton(onClick = { review = null }, modifier = place) {
                    Text(tr("local_data_budget_options.done_reviewing_data_usage", "Done reviewing data usage"))
                }
            }
        } else if (settings.enabled && current?.usage?.lastObservedMillis != null) {
            OutlinedButton(onClick = {
                if (reviewVisible() && state === current) review = current to ZoneId.systemDefault()
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_data_budget_options.review_exact_data_usage",
                "Review exact data usage")) }
        }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        RollingWarningOptions(reportClock, visible)
    }
}

private const val TAG = "chunks.options.data_budget"

@Composable
private fun RollingWarningOptions(now: Long, visible: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<Pair<LocalRollingBudget.Settings, LocalRollingBudget.History?>?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val changed by DevicePreferences.revision.collectAsState()
    LaunchedEffect(now, saving, changed, visible) {
        if (visible && !saving) {
            snapshot = withContext(Dispatchers.IO) {
                try { LocalRollingBudget.read(context) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
        }
    }
    fun save(change: (LocalRollingBudget.Settings) -> LocalRollingBudget.Settings) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                error = !withContext(Dispatchers.IO) { LocalRollingBudget.update(context, change) }
                snapshot = null
            } finally { saving = false }
        }
    }
    if (error) Text(tr("local_data_budget_options.could_not_save_the_rolling_warning", "Could not save the rolling warning."), color = MaterialTheme.colorScheme.error)
    val (settings, history) = snapshot ?: return
    OutlinedButton(onClick = { save { it.copy(enabled = !settings.enabled) } },
        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (settings.enabled) tr("local_data_budget_options.turn_off_rolling_warning_and_clear_history",
            "Turn off rolling warning and clear history") else tr("local_data_budget_options.show_a_rolling_data_warning_in_options",
            "Show a rolling data warning in Options"))
    }
    if (!settings.enabled) return
    Text(tr("local_data_budget_options.counts_downloaded_and_uploaded_torrent_payload_by",
        "Counts downloaded and uploaded torrent payload by reading date. Includes today and the preceding UTC days. This warning " +
        "never pauses transfers. Changing networks below clears the rolling history."))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (days in LocalRollingBudget.WINDOWS) FilterChip(selected = days == settings.days,
            onClick = { save { it.copy(days = days) } }, label = { Text(tr("local_data_budget_options.days", "{days} days", days)) },
            modifier = Modifier.heightIn(min = 48.dp))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (limit in LocalDataBudgetPolicy.LIMITS) FilterChip(selected = limit == settings.limit,
            onClick = { save { it.copy(limit = limit) } }, label = { Text(tr("local_data_budget_options.warn_at",
                "Warn at {limit}",
                LocalDataBudgetText.size(limit))) },
            modifier = Modifier.heightIn(min = 48.dp))
    }
    for (metered in listOf(true, false)) FilterChip(selected = metered == settings.metered,
        onClick = { save { it.copy(metered = metered) } },
        label = { Text(if (metered) tr("local_data_budget_options.metered_and_unknown_readings", "Metered and unknown readings") else tr("common.every_network", "Every network")) },
        modifier = Modifier.heightIn(min = 48.dp))
    val used = history?.total(now, settings.days)
    if (history == null || used == null) {
        Text(tr("local_data_budget_options.waiting_for_a_reading_in_this_window", "Waiting for a reading in this window."))
        return
    }
    val start = now / LocalRollingBudget.DAY - settings.days + 1
    val warning = when {
        used >= settings.limit -> tr("local_data_budget_options.warning_threshold_reached", "Warning threshold reached. ")
        used >= settings.limit - settings.limit / 5 -> tr("local_data_budget_options.at_least_80_used", "At least 80% used. ")
        else -> ""
    }
    Text(tr("local_data_budget_options.of_bytes_last_reading",
        "{warning}{used} of {limit} bytes · last reading {requireNotNull}",
        warning, used, settings.limit, Instant.ofEpochMilli(requireNotNull(history.baseline.lastObservedMillis))),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (history.baseline.countingSinceMillis > start * LocalRollingBudget.DAY ||
        (history.lastGap ?: -1) >= start) Text(tr("local_data_budget_options.partial_window_or_gaps_in_readings_recorded",
            "Partial window or gaps in readings. Recorded bytes may be incomplete."))
}
