package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalQueueActivityOptions(
    modifier: Modifier = Modifier,
    read: () -> LocalQueueActivity? = {
        LocalEngineHolder.current()?.let { engine ->
            engine.queueActivity()?.takeIf { LocalEngineHolder.current() === engine }
        }
    }
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<LocalQueueActivity?>(null) }
    var message by remember { mutableStateOf("Read this device’s native limits and transfer states.") }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Queue activity", Modifier.semantics { heading() })
        Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (!busy) {
                busy = true
                report = null
                message = "Reading the queue…"
                scope.launch {
                    try {
                        report = withContext(Dispatchers.IO) { read() }
                        message = if (report == null) "Could not confirm the full queue. Check that this device’s engine is running."
                            else "Last observation · ${report?.jobs?.size} transfers. Check again for changes."
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        message = "Queue activity unavailable. Check again."
                    } finally {
                        busy = false
                    }
                }
            }
        }) { Text("Check queue activity") }
        report?.let { observed ->
            CopyableClientSettingValues(observed, observed.report(), "Copy queue activity") { report === observed && !busy }
        }
    }
}
