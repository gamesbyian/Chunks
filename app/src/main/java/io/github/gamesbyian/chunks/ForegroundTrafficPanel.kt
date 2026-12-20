package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientTrafficTotals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Explicit foreground observations only. Never splice into background payload history. */
internal data class TrafficReading(val time: Long, val counters: ClientTrafficTotals) {
    fun since(start: TrafficReading): String? {
        if (time <= start.time || counters.scope != start.counters.scope) return null
        val down = counters.downloadedBytes - start.counters.downloadedBytes
        val up = counters.uploadedBytes - start.counters.uploadedBytes
        if (down < 0 || up < 0) return null
        val seconds = (time - start.time) / 1000
        val elapsed = if (seconds == 0L) "under a second" else "$seconds s"
        return "Change in $elapsed · Down ${Units.bytes(down)} · Up ${Units.bytes(up)}"
    }
}

@Composable
internal fun ForegroundTrafficPanel(owner: Any, kind: String, current: () -> Boolean,
    read: suspend () -> ClientTrafficTotals?) {
    if (!current()) return
    val guard = rememberGuardedSettingApply(owner, current)
    key(owner, kind, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision,
        RemoteCredentialLock.capture()) {
        val scope = rememberCoroutineScope()
        var start by remember { mutableStateOf<TrafficReading?>(null) }
        var last by remember { mutableStateOf<TrafficReading?>(null) }
        var busy by remember { mutableStateOf(false) }
        var notice by remember { mutableStateOf("") }
        val touch = Modifier.heightIn(min = 48.dp)
        Column {
            OutlinedButton(enabled = !busy && current(), modifier = touch, onClick = {
                val witness = guard.capture()
                if (!busy && witness.current()) {
                    busy = true
                    scope.launch {
                        try {
                            val totals = withTimeoutOrNull(25_000) { read() }
                            if (!witness.current()) return@launch
                            val sample = TrafficReading(SystemClock.elapsedRealtime(), requireNotNull(totals))
                            val baseline = start
                            notice = ""
                            if (baseline == null || sample.since(baseline) == null) {
                                if (baseline != null) notice = "Counters changed or reset. Started a new measurement."
                                start = sample
                            }
                            last = sample
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) {
                            start = null
                            last = null
                            notice = "No reliable traffic reading. Start a new measurement."
                        } finally { busy = false }
                    }
                }
            }) {
                Text(if (busy) "Reading traffic…" else if (start == null) "Measure client traffic" else "Check traffic again")
            }
            if (notice.isNotEmpty()) Text(notice)
            last?.let { sample ->
                val totals = sample.counters
                val period = if (totals.scope == ClientTrafficTotals.Scope.SESSION) "session" else "all time"
                Text("$kind · $period · Down ${totals.downloadedBytes} bytes · Up ${totals.uploadedBytes} bytes")
                if (kind == "rTorrent") Text("Global throttle counters can include protocol traffic. These totals cover the whole daemon.")
                start?.let { first -> Text(sample.since(first) ?: "Check again to measure the change from this reading.") }
                Text("A restart between checks can hide traffic. Readings clear when you leave this panel or background Chunks.")
                TextButton(enabled = !busy, modifier = touch, onClick = {
                    start = null
                    last = null
                    notice = ""
                }) { Text("Clear measurement") }
            }
        }
    }
}
