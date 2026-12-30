package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TransferHealthReport
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.privacy.LocalPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class HealthExportResult(val message: String, val verified: Boolean = false)

private val healthReportTimestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

/**
 * A single offline support artifact for diagnosing stalled downloads.
 * Never queries/mutates an engine, even when its last view is stale.
 * No torrent names, hashes, paths, trackers or credentials by default.
 */
@Composable
internal fun RemoteTransferHealthExportPanel(
    transfers: List<RemoteTransfer>,
    serverView: String,
    stale: Boolean
) {
    TransferHealthDocumentPanel(
        scope = "rtorrent",
        stale = stale,
        prepare = { names -> TransferHealthReport.remote(transfers, serverView, stale, names) }
    )
}

@Composable
internal fun LocalTransferHealthExportPanel(
    transfers: List<LocalTransferStatus>,
    stale: Boolean
) {
    TransferHealthDocumentPanel(
        scope = "local",
        stale = stale,
        prepare = { names -> TransferHealthReport.local(transfers, stale, names) }
    )
}

@Composable
private fun TransferHealthDocumentPanel(
    scope: String,
    stale: Boolean,
    prepare: (Boolean) -> TransferHealthReport.Prepared
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val privacy = LocalPrivacyScope.current
    val latestPrivacy by rememberUpdatedState(privacy)
    val coroutine = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var includeNames by remember(privacy) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var result by remember(privacy) { mutableStateOf<HealthExportResult?>(null) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = {
                expanded = !expanded
                if (!expanded) includeNames = false
            },
                enabled = !saving, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (expanded) "Close download-health report" else "Save download-health report")
            }
            if (expanded) {
                Text("Transfer health, one observation", style = MaterialTheme.typography.titleMedium)
                Text("This offline report records only the queue snapshot already displayed by Chunks. " +
                    "It cannot prove peer reachability, newly verified bytes or that future downloads will start.",
                    style = MaterialTheme.typography.bodySmall)
                if (stale) Text("The queue is stale; the report will mark its evidence as stale.",
                    color = MaterialTheme.colorScheme.error)
                Text("Private by default: never includes torrent hashes, client endpoints, " +
                    "usernames, credentials, file paths, trackers, private passkeys or raw errors.",
                    style = MaterialTheme.typography.bodySmall)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = includeNames, enabled = !saving, role = Role.Checkbox,
                        onValueChange = { includeNames = it }),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox("TransferHealthExportPanel.1", checked = includeNames, onCheckedChange = null)
                    Text("Include original torrent names (may be sensitive)")
                }
                Text(
                    "Safe export: Chunks makes a new read-only document in its private cache. " +
                        "Android's Share menu lets you choose an app to save or send it. " +
                        "No existing provider document is opened for writing.",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(onClick = {
                    if (saving || lifecycle.currentState != Lifecycle.State.RESUMED) return@Button
                    val withNames = includeNames
                    val foreground = TransferPrivacyRuntime.lifecycleRevision
                    val policy = TransferPrivacyPolicyStore.revision
                    fun current() = lifecycle.currentState == Lifecycle.State.RESUMED &&
                        latestPrivacy == privacy && TransferPrivacyRuntime.lifecycleRevision == foreground &&
                        TransferPrivacyPolicyStore.revision == policy &&
                        (privacy == null || TransferPrivacyRuntime.session.mayAct(privacy))
                    if (!current()) return@Button
                    saving = true
                    includeNames = false
                    result = null
                    val utc = healthReportTimestamp.format(Instant.now())
                    coroutine.launch {
                        try {
                            // This click's prepare closure holds the displayed frame, even if the list refreshes.
                            val captured = withContext(Dispatchers.Default) { prepare(withNames) }
                            if (!current()) {
                                result = HealthExportResult("Report handoff interrupted; Chunks did not modify an external file.")
                                return@launch
                            }
                            OwnedDiagnosticShare.shareReviewed(context, "chunks-${scope}-health-${utc}.json",
                                captured.bytes, "application/json", "download-health report", ::current)
                            result = HealthExportResult(
                                "Prepared a byte-verified read-only report with ${captured.reported} " +
                                    "of ${captured.observed} observed transfer records. " +
                                    "The receiving app has not saved it yet.", verified = true)
                        } catch (cancel: CancellationException) {
                            result = HealthExportResult("Report handoff interrupted; Chunks did not modify an external file.")
                            throw cancel
                        } catch (failure: Exception) {
                            result = HealthExportResult("Report NOT prepared for sharing: " +
                                (failure.message ?: "Private export unavailable") +
                                ". Chunks did not write a picker-returned document.")
                        } finally {
                            saving = false
                        }
                    }
                }, enabled = !saving,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (saving) "Preparing report…" else "Share download-health report")
                }
                result?.let {
                    Text(it.message, color = if (it.verified) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
