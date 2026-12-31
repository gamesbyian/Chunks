package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteCapabilities
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr

/** Read-only "what does this server support" check; sends no torrent command. */
@Composable
internal fun RemoteCapabilityPanel(remote: RTorrentRemote) {
    val scope = rememberCoroutineScope()
    var checking by remember(remote) { mutableStateOf(false) }
    var lines by remember(remote) { mutableStateOf<List<String>?>(null) }
    var showCapabilityDetails by remember(remote) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            checking = true
            showCapabilityDetails = false
            lines = null // A new check cannot reuse a prior result as current evidence.
            scope.launch {
                lines = try {
                    val probe = remote.probe()
                    val graded = RemoteCapabilities.panel(probe)
                    listOf(RemoteCapabilities.summary(probe, graded)) + graded.map { g ->
                        capabilityEvidenceLabel(g)
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { listOf(tr("remote_capability_panel.the_remote_client_did_not_answer_the",
                    "The remote client did not answer the read-only capability check.")) }
                checking = false
            }
        }, enabled = !checking, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(if (checking) tr("common.checking_remote_client", "Checking remote client…") else tr("remote_capability_panel.check_client_capabilities",
                "Check client capabilities"))
        }
        RemoteCapabilityResultAnnouncements(visibleCapabilityLines(lines, showCapabilityDetails))
        if (lines != null && requireNotNull(lines).size > 1) {
            OutlinedButton(
                onClick = { showCapabilityDetails = !showCapabilityDetails },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics {
                        stateDescription = if (showCapabilityDetails) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                    }
            ) {
                Text(if (showCapabilityDetails) tr("remote_capability_panel.hide_capability_details", "Hide capability details") else
                    tr("remote_capability_panel.show_capability_details",
                        "Show capability details ({requireNotNullCount})",
                        requireNotNull(lines).size - 1))
            }
        }
    }
}

/** The first line is the readable result; deeper method evidence is optional. */
internal fun visibleCapabilityLines(lines: List<String>?, expanded: Boolean): List<String>? =
    if (expanded) lines else lines?.take(1)

/** Introspection is read-only evidence, not proof that a command is authorized or works. */
internal fun capabilityEvidenceLabel(graded: RemoteCapabilities.Graded): String = when (graded.status) {
    RemoteCapabilities.Status.ADVERTISED ->
        tr("remote_capability_panel.advertised_not_yet_verified", "Advertised, not yet verified: {featureLabel}", graded.feature.label)
    RemoteCapabilities.Status.MISSING ->
        tr("remote_capability_panel.not_advertised_missing",
            "Not advertised: {featureLabel} (missing {missing})",
            graded.feature.label, graded.missing.joinToString())
    RemoteCapabilities.Status.UNKNOWN ->
        tr("remote_capability_panel.unknown_remote_client_did_not_expose_a",
            "Unknown: {featureLabel} (remote client did not expose a method list)",
            graded.feature.label)
}

/**
 * Keep a persistent, polite live region even before the first probe.
 * TalkBack can then announce a newly completed result or a read-only error
 * without treating a stale prior probe as current evidence.
 */
@Composable
internal fun RemoteCapabilityResultAnnouncements(lines: List<String>?) {
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        lines.orEmpty().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
