package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSessionStatistics
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SessionStatisticsPanel(
    current: () -> LocalSessionStatistics? = { LocalEngineHolder.current()?.sessionStatistics },
    measure: suspend (LocalSessionStatistics) -> List<String>? = { it.measure() },
    sample: suspend (LocalSessionStatistics) -> List<String>? = { it.read() }
) {
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var interval by remember(lifecycle) { mutableStateOf(false) }
    var attempted by remember(lifecycle) { mutableStateOf(false) }
    var report by remember(lifecycle) { mutableStateOf<Pair<LocalSessionStatistics, List<String>>?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Engine statistics", Modifier.semantics { heading() })
        Text("Read totals or compare two samples from the running engine. No names, addresses or paths are collected.")
        fun read(compare: Boolean) {
            if (busy) return
            interval = compare
            val source = current()
            attempted = true
            report = null
            if (source != null) {
                busy = true
                scope.launch {
                    try {
                        val rows = withContext(Dispatchers.Default) {
                            if (compare) measure(source) else sample(source)
                        }
                        if (source === current() && rows != null && lifecycle == TransferPrivacyRuntime.lifecycleRevision)
                            report = source to rows
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        report = null
                    } finally {
                        busy = false
                    }
                }
            }
        }
        OutlinedButton(onClick = { read(false) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).fillMaxWidth()) {
            Text(if (attempted) "Refresh engine statistics" else "Read engine statistics")
        }
        OutlinedButton(onClick = { read(true) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).fillMaxWidth()) {
            Text("Measure rates and peer errors")
        }
        val shown = report
        val status = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        when {
            busy -> Text(if (interval) "Measuring across two engine samples…" else "Waiting for the next engine sample…", status)
            shown != null && shown.first === current() -> {
                CopyableClientSettingValues(shown.first, shown.second, if (interval) "Copy rates and peer errors" else "Copy engine statistics") {
                    report === shown && !busy && shown.first === current() &&
                        lifecycle == TransferPrivacyRuntime.lifecycleRevision
                }
                OutlinedButton(onClick = { report = null; attempted = false },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Hide engine statistics") }
            }
            attempted -> Text("No current sample. Check that the engine is running and refresh.", status)
        }
    }
}
