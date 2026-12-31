package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientPortTest
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/** O078: what one finished test says. A test without an answer never reads as a closed port. */
internal fun portTestReport(kind: String, service: String, result: ClientPortTest?, time: String): String {
    val port = result?.port?.let { tr("client_port_test_panel.incoming_port", "incoming port {value}", it) } ?: tr("client_port_test_panel.incoming_port_2", "incoming port")
    return when (result?.open) {
        true -> tr("client_port_test_panel.open_at_could_reach_s",
            "Open at {time}. {service} could reach {kind}'s {port}.",
            time, service, kind, port)
        false -> tr("client_port_test_panel.closed_at_could_not_reach_s",
            "Closed at {time}. {service} could not reach {kind}'s {port}.",
            time, service, kind, port)
        null -> tr("client_port_test_panel.unknown_at_the_test_gave_no_answer",
            "Unknown at {time}. The test gave no answer, so the port may be open or closed.",
            time)
    }
}

/** O078: the client's own external port test, run only when the person asks for it. */
@Composable
internal fun ClientPortTestPanel(client: TorrentClient, kind: String, current: () -> Boolean) {
    val service = client.portTestService
    if (service != null && current()) {
        val guard = rememberGuardedSettingApply(client, current)
        key(client, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision,
            RemoteCredentialLock.capture()) { PortTest(client, kind, service, guard) }
    }
}

@Composable
private fun PortTest(client: TorrentClient, kind: String, service: String, guard: GuardedSettingApply) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("client_port_test_panel.asks_to_connect_to_its_incoming_port",
            "{kind} asks {service} to connect to its incoming port. That service sees the address of the computer {kind} runs on. " +
            "This does not test this device.",
            kind, service), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            val witness = guard.capture()
            if (!busy && witness.current()) {
                busy = true
                report = null
                scope.launch {
                    try {
                        val result = try {
                            withTimeoutOrNull(45_000) { client.testIncomingPort() }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            null
                        }
                        if (witness.current()) report = portTestReport(kind, service, result,
                            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date()))
                    } finally { busy = false }
                }
            }
        }) { Text(if (busy) tr("client_port_test_panel.testing_incoming_port", "Testing incoming port…") else tr("client_port_test_panel.test_incoming_port", "Test incoming port")) }
        report?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}
