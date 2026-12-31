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
import io.github.gamesbyian.chunks.l10n.tr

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
                Text(if (expanded) tr("transfer_health_export_panel.close_download_health_report", "Close download-health report") else tr("transfer_health_export_panel.save_download_health_report",
                    "Save download-health report"))
            }
            if (expanded) {
                Text(tr("transfer_health_export_panel.transfer_health_one_observation", "Transfer health, one observation"), style = MaterialTheme.typography.titleMedium)
                Text(tr("transfer_health_export_panel.this_offline_report_records_only_the_queue",
                    "This offline report records only the queue snapshot already displayed by Chunks. It cannot prove peer " +
                    "reachability, newly verified bytes or that future downloads will start."),
                    style = MaterialTheme.typography.bodySmall)
                if (stale) Text(tr("transfer_health_export_panel.the_queue_is_stale_the_report_will",
                    "The queue is stale; the report will mark its evidence as stale."),
                    color = MaterialTheme.colorScheme.error)
                Text(tr("transfer_health_export_panel.private_by_default_never_includes_torrent_hashes",
                    "Private by default: never includes torrent hashes, client endpoints, usernames, credentials, file paths, " +
                    "trackers, private passkeys or raw errors."),
                    style = MaterialTheme.typography.bodySmall)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = includeNames, enabled = !saving, role = Role.Checkbox,
                        onValueChange = { includeNames = it }),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox("TransferHealthExportPanel.1", checked = includeNames, onCheckedChange = null)
                    Text(tr("transfer_health_export_panel.include_original_torrent_names_may_be_sensitive",
                        "Include original torrent names (may be sensitive)"))
                }
                Text(
                    tr("transfer_health_export_panel.safe_export_chunks_makes_a_new_read",
                        "Safe export: Chunks makes a new read-only document in its private cache. Android's Share menu lets you " +
                        "choose an app to save or send it. No existing provider document is opened for writing."),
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
                                result = HealthExportResult(tr("transfer_health_export_panel.report_handoff_interrupted_chunks_did_not_modify",
                                    "Report handoff interrupted; Chunks did not modify an external file."))
                                return@launch
                            }
                            OwnedDiagnosticShare.shareReviewed(context, "chunks-${scope}-health-${utc}.json",
                                captured.bytes, "application/json", tr("transfer_health_export_panel.download_health_report",
                                    "download-health report"), ::current)
                            result = HealthExportResult(
                                tr("transfer_health_export_panel.prepared_a_byte_verified_read_only_report",
                                    "Prepared a byte-verified read-only report with {reported} of {observed} observed transfer " +
                                    "records. The receiving app has not saved it yet.",
                                    captured.reported, captured.observed), verified = true)
                        } catch (cancel: CancellationException) {
                            result = HealthExportResult(tr("transfer_health_export_panel.report_handoff_interrupted_chunks_did_not_modify",
                                "Report handoff interrupted; Chunks did not modify an external file."))
                            throw cancel
                        } catch (failure: Exception) {
                            result = HealthExportResult(tr("transfer_health_export_panel.report_not_prepared_for_sharing_chunks_did",
                                "Report NOT prepared for sharing: {failureMessage}. Chunks did not write a picker-returned document.",
                                (failure.message ?: tr("common.private_export_unavailable", "Private export unavailable"))))
                        } finally {
                            saving = false
                        }
                    }
                }, enabled = !saving,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (saving) tr("transfer_health_export_panel.preparing_report", "Preparing report…") else tr("transfer_health_export_panel.share_download_health_report",
                        "Share download-health report"))
                }
                result?.let {
                    Text(it.message, color = if (it.verified) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
