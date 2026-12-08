package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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

    fun status(state: LocalDataBudgetStore.State): String? {
        val held = state.held
        if (held == 0) return null
        return (if (held == 1) "1 transfer is paused for the data limit" else "$held transfers are paused for the data limit") +
            ". Chunks will not resume them by itself; resume each in Transfers when you are ready." +
            (if (state.unconfirmed > 0) " ${state.unconfirmed} pause request" +
                (if (state.unconfirmed == 1) " was" else "s were") + " not confirmed; check Transfers." else "")
    }
}

/** Options → Downloads & storage: the opt-in monthly data limit for This device. */
@Composable
internal fun LocalDataBudgetOptions(storeFactory: (android.content.Context) -> LocalDataBudgetStore = ::LocalDataBudgetStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var store by remember { mutableStateOf<LocalDataBudgetStore?>(null) }
    var state by remember { mutableStateOf<LocalDataBudgetStore.State?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var writesPending by remember { mutableIntStateOf(0) }
    // One lock for the periodic reread and every save: a reread that began before a save can never replace the
    // saved state afterwards, and each save changes the freshly stored settings, never a stale copy of them.
    val lock = remember { Mutex() }
    LaunchedEffect(Unit) {
        val s = withContext(Dispatchers.IO) { storeFactory(context) }
        store = s
        // The service counts on its own lane; reread while this panel is shown.
        while (true) { lock.withLock { state = withContext(Dispatchers.IO) { s.read() } }; delay(5_000) }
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
            Switch(checked = settings.enabled, onCheckedChange = null)
        }
        Text("Chunks counts the torrent data that transfers on this device download and upload, while it runs " +
            "them. Network overhead and other apps are not included, so your carrier may count more. When the " +
            "limit is reached, running transfers are paused once. Chunks never resumes them by itself, even " +
            "after the monthly reset. Turning this on starts a new count.",
            style = MaterialTheme.typography.bodySmall)
        if (current != null && settings.enabled) {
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
            if (settings.meteredOnly) Text("Android decides which networks are metered. If it cannot tell, the data is " +
                "counted. Transfers are paused only while you are on a metered network.",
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
        current?.let(LocalDataBudgetText::status)?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Yellow,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.status"))
        }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

private const val TAG = "chunks.options.data_budget"
