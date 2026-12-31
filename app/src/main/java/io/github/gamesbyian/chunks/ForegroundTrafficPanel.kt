package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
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
import io.github.gamesbyian.chunks.l10n.tr

/** Explicit foreground observations only. Never splice into background payload history. */
internal data class TrafficReading(val time: Long, val counters: ClientTrafficTotals) {
    fun since(start: TrafficReading): String? {
        if (time <= start.time || counters.scope != start.counters.scope) return null
        val down = counters.downloadedBytes - start.counters.downloadedBytes
        val up = counters.uploadedBytes - start.counters.uploadedBytes
        if (down < 0 || up < 0) return null
        val seconds = (time - start.time) / 1000
        val elapsed = if (seconds == 0L) tr("common.under_a_second", "under a second") else "$seconds s"
        return tr("foreground_traffic_panel.change_in_down_up",
            "Change in {elapsed} · Down {down} · Up {up}",
            elapsed, Units.bytes(down), Units.bytes(up))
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
                                if (baseline != null) notice = tr("foreground_traffic_panel.counters_changed_or_reset_started_a_new",
                                    "Counters changed or reset. Started a new measurement.")
                                start = sample
                            }
                            last = sample
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) {
                            start = null
                            last = null
                            notice = tr("foreground_traffic_panel.no_reliable_traffic_reading_start_a_new",
                                "No reliable traffic reading. Start a new measurement.")
                        } finally { busy = false }
                    }
                }
            }) {
                Text(if (busy) tr("foreground_traffic_panel.reading_traffic", "Reading traffic…") else if (start == null) tr("foreground_traffic_panel.measure_client_traffic",
                    "Measure client traffic") else tr("foreground_traffic_panel.check_traffic_again",
                    "Check traffic again"))
            }
            if (notice.isNotEmpty()) Text(notice)
            last?.let { sample ->
                val totals = sample.counters
                val period = if (totals.scope == ClientTrafficTotals.Scope.SESSION) tr("foreground_traffic_panel.session", "session") else tr("foreground_traffic_panel.all_time",
                    "all time")
                Text(tr("foreground_traffic_panel.down_bytes_up_bytes",
                    "{kind} · {period} · Down {downloadedBytes} bytes · Up {uploadedBytes} bytes",
                    kind, period, totals.downloadedBytes, totals.uploadedBytes))
                if (kind == "rTorrent") Text(tr("foreground_traffic_panel.global_throttle_counters_can_include_protocol_traffic",
                    "Global throttle counters can include protocol traffic. These totals cover the whole daemon."))
                start?.let { first -> Text(sample.since(first) ?: tr("foreground_traffic_panel.check_again_to_measure_the_change_from",
                    "Check again to measure the change from this reading.")) }
                Text(tr("foreground_traffic_panel.a_restart_between_checks_can_hide_traffic",
                    "A restart between checks can hide traffic. Readings clear when you leave this panel or background Chunks."))
                TextButton(enabled = !busy, modifier = touch, onClick = {
                    start = null
                    last = null
                    notice = ""
                }) { Text(tr("foreground_traffic_panel.clear_measurement", "Clear measurement")) }
            }
        }
    }
}
