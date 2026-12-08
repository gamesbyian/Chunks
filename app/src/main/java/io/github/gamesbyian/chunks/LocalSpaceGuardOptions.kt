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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object LocalSpaceGuardText {
    const val NOTIFICATION_ID = 4103
    const val TITLE = "Downloads paused: storage low"

    fun size(bytes: Long): String = if (bytes >= LocalSpaceGuardPolicy.GIB)
        String.format(java.util.Locale.ROOT, "%.1f GiB", bytes.toDouble() / LocalSpaceGuardPolicy.GIB)
        else String.format(java.util.Locale.ROOT, "%.0f MiB", bytes.toDouble() / (1024 * 1024))

    fun notice(held: Int, free: Long?): String =
        (if (held == 1) "1 download was paused" else "$held downloads were paused") +
            (free?.let { " because only ${size(it)} is free" } ?: " because storage is low") +
            ". Completed transfers keep sharing. Free some space, then resume them in Transfers."

    fun status(state: LocalSpaceGuardStore.State): String? {
        val held = state.held
        if (held == 0) return null
        return (if (held == 1) "1 download is paused for low storage" else "$held downloads are paused for low storage") +
            (state.lastFreeBytes?.let { " (${size(it)} free at last check)" } ?: "") +
            ". Chunks will not resume them by itself; resume each in Transfers when you are ready." +
            (if (state.unconfirmed > 0) " ${state.unconfirmed} pause request" +
                (if (state.unconfirmed == 1) " was" else "s were") + " not confirmed; check Transfers." else "")
    }
}

/** Options → Downloads & storage: the opt-in low-storage hold and what it currently holds. */
@Composable
internal fun LocalSpaceGuardOptions(storeFactory: (android.content.Context) -> LocalSpaceGuardStore = ::LocalSpaceGuardStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var store by remember { mutableStateOf<LocalSpaceGuardStore?>(null) }
    var state by remember { mutableStateOf<LocalSpaceGuardStore.State?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var writesPending by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        val s = withContext(Dispatchers.IO) { storeFactory(context) }
        store = s
        // The service updates holds on its own lane; reread while this panel is shown.
        while (true) { state = withContext(Dispatchers.IO) { s.read() }; delay(5_000) }
    }
    fun save(next: LocalSpaceGuardPolicy.Settings) {
        val s = store ?: return
        writesPending++
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) { s.setSettings(next) }
                state = withContext(Dispatchers.IO) { s.read() }
                notice = if (ok) null else "The storage setting could not be saved."
            } finally {
                writesPending--
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Low storage", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() })
        val current = state
        val settings = current?.settings ?: LocalSpaceGuardPolicy.Settings()
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = settings.enabled, enabled = current != null, role = Role.Switch,
            onValueChange = { save(settings.copy(enabled = it)) }
        ).testTag("chunks.options.space_guard"), verticalAlignment = Alignment.CenterVertically) {
            Text("Pause downloads when storage runs low", Modifier.weight(1f))
            Switch(checked = settings.enabled, onCheckedChange = null)
        }
        Text("While Chunks is running transfers, a download on this device is paused when the storage it saves to has less free space than you choose here. Completed transfers keep sharing, and Chunks never resumes a paused download by itself.",
            style = MaterialTheme.typography.bodySmall)
        if (current != null && settings.enabled) {
            val confirmed = buildList {
                add("Free-space floor · ${settings.floorBytes} B")
                if (current.held > 0) current.lastFreeBytes?.let { add("Free at last check · $it B") }
            }
            CopyableClientSettingValues(
                owner = current, displayed = listOf("Keep ${LocalSpaceGuardText.size(settings.floorBytes)} free"),
                complete = confirmed, copyLabel = "Copy saved storage limit",
                current = { state == current && writesPending == 0 }
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LocalSpaceGuardPolicy.FLOORS.forEach { floor ->
                    FilterChip(selected = settings.floorBytes == floor, onClick = { save(settings.copy(floorBytes = floor)) },
                        label = { Text(LocalSpaceGuardText.size(floor)) }, modifier = Modifier.heightIn(min = 48.dp))
                }
            }
        }
        current?.let(LocalSpaceGuardText::status)?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Yellow,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("chunks.options.space_guard.status"))
        }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
