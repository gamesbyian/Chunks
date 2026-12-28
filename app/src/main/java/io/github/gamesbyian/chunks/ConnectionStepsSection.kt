package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientConnectionSteps
import io.github.gamesbyian.chunks.rpc.ClientConnectionSteps.Outcome
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val CONNECTION_STEPS_TAG = "chunks.connection.steps"

/** In the connection form: finds the step at which reaching this address stops. */
@Composable
internal fun ConnectionStepsSection(address: String, name: String, enabled: Boolean,
                                    check: (URI, String, () -> Boolean, (ClientConnectionSteps.Result) -> Unit) -> Unit = { target, account, live, report ->
                                        ClientConnectionSteps.run(target, account, live = live, report = report) }) {
    val scope = rememberCoroutineScope()
    val target = remember(address) { ClientConnectionSteps.target(address) }
    var results by remember(target, name) { mutableStateOf<List<ClientConnectionSteps.Result>>(emptyList()) }
    var running by remember(target, name) { mutableStateOf<Job?>(null) }
    var failed by remember(target, name) { mutableStateOf(false) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ResponsiveActionGroup(maxColumns = 2) { place ->
            TextButton({
                results = emptyList()
                failed = false
                running = scope.launch {
                    val own = this
                    try {
                        withContext(Dispatchers.IO) {
                            check(requireNotNull(target), name, { own.isActive }) { step -> own.launch { results = results + step } }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failed = true
                    } finally { if (running === own.coroutineContext[Job]) running = null }
                }
            }, place.testTag("$CONNECTION_STEPS_TAG.start"), enabled = enabled && target != null && running == null) {
                Text(if (running == null) "Check the way to this address" else "Checking each step…")
            }
            if (running != null) OutlinedButton({ running?.cancel(); running = null }, place.testTag("$CONNECTION_STEPS_TAG.stop")) { Text("Stop checking") }
        }
        if (results.isNotEmpty()) Column(Modifier.testTag("$CONNECTION_STEPS_TAG.results").semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (result in results) ConnectionStep(result)
            if (running == null) Text("No login was sent. Connect checks the login.", style = MaterialTheme.typography.bodySmall)
        }
        if (failed) Text("The check could not be completed.", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun ConnectionStep(result: ClientConnectionSteps.Result) {
    val state = when (result.outcome) {
        Outcome.PASSED -> "OK · ${result.millis} ms"
        Outcome.FAILED -> "Failed"
        Outcome.NOT_NEEDED -> "Not needed"
        Outcome.NOT_TRIED -> "Not tried"
    }
    Text("${result.step.label}: $state", style = MaterialTheme.typography.bodyMedium,
        color = if (result.outcome == Outcome.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (result.outcome != Outcome.NOT_TRIED) Text(result.detail, style = MaterialTheme.typography.bodySmall)
}
