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

internal object LocalDataBudgetText {
    const val NOTIFICATION_ID = 4104
    const val TITLE = "Transfers paused: data limit reached"

    fun size(bytes: Long): String = if (bytes >= LocalDataBudgetPolicy.GIB)
        String.format(java.util.Locale.ROOT, "%.1f GiB", bytes.toDouble() / LocalDataBudgetPolicy.GIB)
        else String.format(java.util.Locale.ROOT, "%.0f MiB", bytes.toDouble() / (1024 * 1024))

    private fun date(millis: Long, zone: ZoneId) =
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(Instant.ofEpochMilli(millis).atZone(zone))

    fun notice(held: Int, used: Long?, limit: Long): String =
        (if (held == 1) "1 transfer on this device was paused" else "$held transfers on this device were paused") +
            " because ${used?.let(::size) ?: "the data"} counted this period reached your ${size(limit)} limit. " +
            "Chunks will not resume them by itself, not even when the period resets."

    fun usage(state: LocalDataBudgetStore.State, zone: ZoneId = ZoneId.systemDefault()): String? {
        if (!state.settings.enabled) return null
        val u = state.usage ?: return "Counting starts with the next status check while transfers run."
        val next = LocalDataBudgetPolicy.nextReset(u.periodStartMillis, zone)
        return "Used ${size(u.usedBytes)} of ${size(state.settings.limitBytes)}" +
            (if (u.countingSinceMillis > u.periodStartMillis) " since counting began on ${date(u.countingSinceMillis, zone)}"
                else " since ${date(u.periodStartMillis, zone)}") +
            ". Resets ${date(next, zone)}."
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
            (if (confirmed == 1) "1 transfer is paused for the data limit" else "$confirmed transfers are paused for the data limit") +
                ". Chunks will not resume them by itself. Resume each in Transfers when you are ready."
        } else null
        val pendingText = if (pending > 0) {
            if (pending == 1) "1 data-limit pause request is unconfirmed. Check Transfers."
            else "$pending data-limit pause requests are unconfirmed. Check Transfers."
        } else null
        return listOfNotNull(heldText, pendingText).joinToString(" ").takeIf(String::isNotEmpty)
    }

    fun exactUsage(state: LocalDataBudgetStore.State, zone: ZoneId): String? {
        val settings = state.settings
        val usage = state.usage ?: return null
        val sampled = usage.lastObservedMillis ?: return null
        if (!settings.enabled) return null
        return buildList {
            add("Local monthly data usage")
            if (usage.incomplete) add("Incomplete period · some payload readings were unavailable")
            add("Recorded payload · ${usage.usedBytes} bytes")
            add("Monthly limit · ${settings.limitBytes} bytes")
            add("Scope · " + if (settings.meteredOnly) "Android metered and unknown-metering readings" else "All networks")
            add("Counting began · ${Instant.ofEpochMilli(usage.countingSinceMillis)}")
            add("Last reading · ${Instant.ofEpochMilli(sampled)}")
            if (approachingLimit(state, sampled, zone)) add("Recorded usage was at least 80% of the data limit.")
            if (LocalDataBudgetPolicy.periodStart(sampled, settings.resetDay, zone) == usage.periodStartMillis) {
                val reset = Instant.ofEpochMilli(LocalDataBudgetPolicy.nextReset(usage.periodStartMillis, zone))
                add("Next reset · ${reset.atZone(zone).toOffsetDateTime()} (${zone.id})")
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
                    val ok = withContext(Dispatchers.IO) { s.setSettings(change(s.read().settings)) }
                    state = withContext(Dispatchers.IO) { s.read() }
                    notice = if (ok) null else "The data limit setting could not be saved."
                }
            } finally {
                writesPending--
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Data limit", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() })
        val current = state
        val settings = current?.settings ?: LocalDataBudgetPolicy.Settings()
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = settings.enabled, enabled = current != null, role = Role.Switch,
            onValueChange = { on -> save { it.copy(enabled = on) } }
        ).testTag(TAG), verticalAlignment = Alignment.CenterVertically) {
            Text("Pause transfers at a monthly data limit", Modifier.weight(1f))
            ChunksSwitch(identity = "monthly-limit", checked = settings.enabled, onCheckedChange = null)
        }
        Text("Chunks counts the torrent data that transfers on this device download and upload, while it runs " +
            "them. Network overhead and other apps are not included, so your carrier may count more. When the " +
            "limit is reached, running transfers are paused once. Chunks never resumes them by itself, even " +
            "after the monthly reset. Turning this on starts a new count.",
            style = MaterialTheme.typography.bodySmall)
        if (current != null && settings.enabled) {
            if (current.usage?.incomplete == true)
                Text("Some payload readings were unavailable. This period’s total may be low. Counting resumes from the next valid reading.")
            Text("Download and upload counters reset separately. A lower counter contributes its new value. Readings can lag behind traffic.")
            val networkLabel = if (settings.meteredOnly) "Mobile and other metered data" else "All networks"
            val confirmed = buildList {
                add("Monthly data limit · ${settings.limitBytes} B")
                add(networkLabel)
                add("Resets on day ${settings.resetDay} of each month")
                current.usage?.let { add("Counted payload · ${it.usedBytes} B") }
            }
            CopyableClientSettingValues(
                owner = current, displayed = listOf("Monthly limit · ${LocalDataBudgetText.size(settings.limitBytes)}"),
                complete = confirmed, copyLabel = "Copy saved data limit",
                current = { state == current && writesPending == 0 }
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LocalDataBudgetPolicy.LIMITS.forEach { limit ->
                    FilterChip(selected = settings.limitBytes == limit, onClick = { save { it.copy(limitBytes = limit) } },
                        label = { Text(LocalDataBudgetText.size(limit)) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.limit"))
                }
            }
            Text("Count:", style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = settings.meteredOnly, onClick = { save { it.copy(meteredOnly = true) } },
                    label = { Text("Mobile and other metered data") },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.metered"))
                FilterChip(selected = !settings.meteredOnly, onClick = { save { it.copy(meteredOnly = false) } },
                    label = { Text("All networks") }, modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.all"))
            }
            if (settings.meteredOnly) Text("Chunks uses Android's network classification at each payload reading. " +
                "Readings with unknown metering count toward the limit. Transfers are paused only on a confirmed metered network.",
                style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { save { it.copy(resetDay = (it.resetDay - 1).coerceAtLeast(1)) } },
                    enabled = settings.resetDay > 1, modifier = Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = "Earlier reset day" }) { Text("−") }
                Text("Resets on day ${settings.resetDay} of each month", Modifier.weight(1f).testTag("$TAG.reset_day"),
                    style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { save { it.copy(resetDay = (it.resetDay + 1).coerceAtMost(28)) } },
                    enabled = settings.resetDay < 28, modifier = Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = "Later reset day" }) { Text("+") }
            }
        }
        current?.let { LocalDataBudgetText.usage(it) }?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$TAG.usage"))
        }
        if (current != null && LocalDataBudgetText.approachingLimit(current, reportClock, ZoneId.systemDefault())) {
            Text("Recorded usage for this period is at least 80% of the data limit.",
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
                }, enabled = !copying, modifier = place) { Text("Copy recorded data usage") }
                OutlinedButton(onClick = { review = null }, modifier = place) {
                    Text("Done reviewing data usage")
                }
            }
        } else if (settings.enabled && current?.usage?.lastObservedMillis != null) {
            OutlinedButton(onClick = {
                if (reviewVisible() && state === current) review = current to ZoneId.systemDefault()
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review exact data usage") }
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
    if (error) Text("Could not save the rolling warning.", color = MaterialTheme.colorScheme.error)
    val (settings, history) = snapshot ?: return
    OutlinedButton(onClick = { save { it.copy(enabled = !settings.enabled) } },
        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (settings.enabled) "Turn off rolling warning and clear history" else "Show a rolling data warning in Options")
    }
    if (!settings.enabled) return
    Text("Counts downloaded and uploaded torrent payload by reading date. Includes today and the preceding UTC days. " +
        "This warning never pauses transfers. Changing networks below clears the rolling history.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (days in LocalRollingBudget.WINDOWS) FilterChip(selected = days == settings.days,
            onClick = { save { it.copy(days = days) } }, label = { Text("$days days") },
            modifier = Modifier.heightIn(min = 48.dp))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (limit in LocalDataBudgetPolicy.LIMITS) FilterChip(selected = limit == settings.limit,
            onClick = { save { it.copy(limit = limit) } }, label = { Text("Warn at " + LocalDataBudgetText.size(limit)) },
            modifier = Modifier.heightIn(min = 48.dp))
    }
    for (metered in listOf(true, false)) FilterChip(selected = metered == settings.metered,
        onClick = { save { it.copy(metered = metered) } },
        label = { Text(if (metered) "Metered and unknown readings" else "Every network") },
        modifier = Modifier.heightIn(min = 48.dp))
    val used = history?.total(now, settings.days)
    if (history == null || used == null) {
        Text("Waiting for a reading in this window.")
        return
    }
    val start = now / LocalRollingBudget.DAY - settings.days + 1
    val warning = when {
        used >= settings.limit -> "Warning threshold reached. "
        used >= settings.limit - settings.limit / 5 -> "At least 80% used. "
        else -> ""
    }
    Text("$warning$used of ${settings.limit} bytes · last reading " +
        Instant.ofEpochMilli(requireNotNull(history.baseline.lastObservedMillis)),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (history.baseline.countingSinceMillis > start * LocalRollingBudget.DAY ||
        (history.lastGap ?: -1) >= start) Text("Partial window or gaps in readings. Recorded bytes may be incomplete.")
}
